package crow.style

import crow.motion.Spring
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.Shape
import crow.ui.TextStyle
import crow.ui.UiEnv
import crow.ui.Unspecified
import crow.ui.applyBorder
import crow.ui.applyShape
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.node.addRelativeDynamicPadding
import crow.ui.node.addRelativePadding
import crow.ui.node.anchorSurface
import crow.ui.node.setShadowStage
import crow.ui.writeBorder
import kotlin.time.Duration.Companion.milliseconds

/**
 * Spring configuration controlling how styled properties animate when an [Interaction] state or
 * dynamic color token changes (RFC §13.2).
 *
 * - `spatial` drives geometric/motion layer properties (`scale` and `offset`) and may bounce.
 * - `effects` drives visual appearance properties (`background`, `overlay`, `alpha`, and
 *   `elevation`) and should normally be critically damped (no overshoot).
 *
 * Provided to subtrees via [LocalMotionScheme].
 *
 * @param spatial Spring used for spatial layer animations (`scale`, `offset`).
 * @param effects Spring used for non-spatial appearance animations (`background`, `overlay`,
 *   `alpha`, `elevation`).
 */
public class MotionScheme(public val spatial: Spring, public val effects: Spring) {
    /** Built-in motion scheme presets. */
    public companion object {
        /** Quick and calm with no bounce: the default motion scheme. */
        public val Standard: MotionScheme =
            MotionScheme(spatial = Spring(350.milliseconds), effects = Spring(200.milliseconds))

        /** Slightly bouncy spatial spring paired with a critically damped effects spring. */
        public val Bouncy: MotionScheme =
            MotionScheme(
                spatial = Spring(400.milliseconds, bounce = 0.25f),
                effects = Spring(200.milliseconds),
            )
    }
}

/**
 * Context providing the [MotionScheme] that [Modifier.style] reads at mount time to animate state
 * and token transitions in this subtree (defaults to [MotionScheme.Standard]).
 */
public val LocalMotionScheme: crow.signals.Context<MotionScheme> = contextOf(MotionScheme.Standard)

/** A color given as a value: it can't change, so a phase holding only these needs no binding. */
internal class ConstColor(val color: Int) : () -> Int {
    override fun invoke(): Int = color
}

/**
 * Internal property bag holding the resolved attributes of one [Style] base block or state block.
 * Constructed and populated exclusively through [style], [StyleScope], and [StylePropsScope].
 */
public class StyleProps internal constructor() {
    internal var background: (() -> Int)? = null
    internal var contentColor: (() -> Int)? = null
    internal var overlay: (() -> Int)? = null
    internal var borderWidth: Dp? = null
    internal var borderColor: (() -> Int)? = null
    internal var shape: Shape? = null
    internal var padding: FloatArray? = null // dp: start, top, end, bottom
    internal var alpha: Float? = null
    internal var scale: Float? = null
    internal var elevation: Dp? = null
    internal var offset: FloatArray? = null // dp: x, y
    internal var textStyle: (() -> TextStyle)? = null

    /** Copies every property [other] sets over this one's. */
    internal fun overlay(other: StyleProps) {
        other.background?.let { background = it }
        other.contentColor?.let { contentColor = it }
        other.overlay?.let { overlay = it }
        other.borderWidth?.let { borderWidth = it }
        other.borderColor?.let { borderColor = it }
        other.shape?.let { shape = it }
        other.padding?.let { padding = it }
        other.alpha?.let { alpha = it }
        other.scale?.let { scale = it }
        other.elevation?.let { elevation = it }
        other.offset?.let { offset = it }
        other.textStyle?.let { textStyle = it }
    }

    internal fun copy(): StyleProps = StyleProps().also { it.overlay(this) }

    internal val hasDraw: Boolean
        get() = background != null || overlay != null || borderColor != null

    internal val hasLayer: Boolean
        get() = alpha != null || scale != null || elevation != null || offset != null

    internal val drawIsConstant: Boolean
        get() =
            (background == null || background is ConstColor) &&
                (overlay == null || overlay is ConstColor) &&
                (borderColor == null || borderColor is ConstColor)
}

/**
 * Builder scope for declaring visual and layout properties inside a [style] base block or one of
 * [StyleScope]'s state override blocks (RFC §13.2).
 *
 * Color properties accept either a constant ARGB [Int] or a lambda `() -> Int`. Constant colors
 * need no reactive binding if no state block overrides them; lambdas are evaluated inside the
 * node's draw-phase binding so reads of theme tokens or signals stay live and automatically track
 * updates.
 */
public open class StylePropsScope
internal constructor(internal val props: StyleProps, private val inState: Boolean = false) {
    /**
     * Sets a constant ARGB background color (draw phase; springs with [MotionScheme.effects] on
     * state changes).
     */
    public fun background(color: Int) {
        props.background = ConstColor(color)
    }

    /**
     * Sets a reactive ARGB background color evaluated in the node's draw binding (springs with
     * [MotionScheme.effects]).
     */
    public fun background(color: () -> Int) {
        props.background = color
    }

    /**
     * Sets a constant ARGB content color for descendants (text, icons) that do not specify one.
     *
     * Not applied directly by [Modifier.style]; unstyled components read it via
     * [Style.contentColor] and provide it through `LocalContentColor`.
     */
    public fun contentColor(color: Int) {
        props.contentColor = ConstColor(color)
    }

    /**
     * Sets a reactive ARGB content color evaluated when unstyled components resolve
     * [Style.contentColor] for `LocalContentColor`.
     */
    public fun contentColor(color: () -> Int) {
        props.contentColor = color
    }

    /**
     * Sets a constant ARGB overlay tint drawn over the background and under content (draw phase;
     * springs with [MotionScheme.effects]). Typically a translucent color for press, hover, or
     * focus feedback.
     */
    public fun overlay(color: Int) {
        props.overlay = ConstColor(color)
    }

    /**
     * Sets a reactive ARGB overlay tint drawn over the background and under content (draw phase;
     * springs with [MotionScheme.effects]).
     */
    public fun overlay(color: () -> Int) {
        props.overlay = color
    }

    /**
     * Sets a border stroke of [width] and constant ARGB [color] (draw phase; updates immediately
     * without animation).
     */
    public fun border(width: Dp, color: Int) {
        props.borderWidth = width
        props.borderColor = ConstColor(color)
    }

    /**
     * Sets a border stroke of [width] and reactive ARGB [color] evaluated in the draw binding
     * (updates immediately).
     */
    public fun border(width: Dp, color: () -> Int) {
        props.borderWidth = width
        props.borderColor = color
    }

    /**
     * Sets the [Shape] used for the background, overlay, and border (draw phase; switches
     * immediately without re-measure).
     */
    public fun shape(shape: Shape) {
        props.shape = shape
    }

    /**
     * Sets uniform inner padding on all four sides inside the background (layout phase; snaps on
     * state change).
     */
    public fun padding(all: Dp) {
        props.padding = floatArrayOf(all.value, all.value, all.value, all.value)
    }

    /**
     * Sets symmetric [horizontal] and [vertical] inner padding inside the background (layout phase;
     * snaps on state change).
     */
    public fun padding(horizontal: Dp = 0.dp, vertical: Dp = 0.dp) {
        props.padding =
            floatArrayOf(horizontal.value, vertical.value, horizontal.value, vertical.value)
    }

    /**
     * Sets node opacity in `0f..1f` (layer phase; springs with [MotionScheme.effects], no
     * re-measure or re-record).
     */
    public fun alpha(alpha: Float) {
        props.alpha = alpha
    }

    /**
     * Sets uniform scale about the node's center (layer phase; springs with [MotionScheme.spatial],
     * no re-measure).
     */
    public fun scale(scale: Float) {
        props.scale = scale
    }

    /** Sets shadow elevation (layer phase; springs with [MotionScheme.effects]). */
    public fun elevation(elevation: Dp) {
        props.elevation = elevation
    }

    /**
     * Translates the node visually by ([x], [y]) without affecting layout (layer phase; springs
     * with [MotionScheme.spatial]).
     */
    public fun offset(x: Dp = 0.dp, y: Dp = 0.dp) {
        props.offset = floatArrayOf(x.value, y.value)
    }

    /**
     * Sets the default [TextStyle] for text inside an unstyled component (provided via
     * `LocalTextStyle`; not applied directly by [Modifier.style]).
     *
     * Must be called in the style's base block only: calling it inside a state block throws
     * [IllegalArgumentException].
     */
    public fun textStyle(style: TextStyle) {
        require(!inState) {
            "textStyle can't change per state yet: set it in the style's base block"
        }
        props.textStyle = { style }
    }

    /**
     * Sets the default [TextStyle] from a theme: [style] is read when the component mounts, so one
     * shared style value (`ButtonDefaults.Filled`) follows whichever typography is in scope there.
     *
     * Like the constant overload, base block only.
     */
    public fun textStyle(style: () -> TextStyle) {
        require(!inState) {
            "textStyle can't change per state yet: set it in the style's base block"
        }
        props.textStyle = style
    }
}

/**
 * Top-level builder scope for [style] (RFC §13.2): inherits base property setters from
 * [StylePropsScope] and adds interaction-state override blocks.
 *
 * Calling the same state block more than once merges its properties rather than replacing earlier
 * ones. When multiple states are active simultaneously, precedence follows [Style]'s fixed order
 * (lowest to highest): [selected], [error], [hovered], [focused], [focusVisible], [dragged],
 * [pressed], [disabled].
 */
public class StyleScope
internal constructor(props: StyleProps, private val states: MutableMap<Int, StyleProps>) :
    StylePropsScope(props) {
    private fun state(flag: Int, block: StylePropsScope.() -> Unit) {
        StylePropsScope(states.getOrPut(flag) { StyleProps() }, inState = true).block()
    }

    /** Overrides applied while [Interaction.PRESSED] is active. */
    public fun pressed(block: StylePropsScope.() -> Unit): Unit = state(Interaction.PRESSED, block)

    /** Overrides applied while [Interaction.FOCUSED] is active. */
    public fun focused(block: StylePropsScope.() -> Unit): Unit = state(Interaction.FOCUSED, block)

    /**
     * Overrides applied while [Interaction.FOCUS_VISIBLE] is active (keyboard/D-pad focus ring).
     */
    public fun focusVisible(block: StylePropsScope.() -> Unit): Unit =
        state(Interaction.FOCUS_VISIBLE, block)

    /** Overrides applied while [Interaction.HOVERED] is active. */
    public fun hovered(block: StylePropsScope.() -> Unit): Unit = state(Interaction.HOVERED, block)

    /** Overrides applied while [Interaction.DRAGGED] is active. */
    public fun dragged(block: StylePropsScope.() -> Unit): Unit = state(Interaction.DRAGGED, block)

    /** Overrides applied while [Interaction.SELECTED] is active. */
    public fun selected(block: StylePropsScope.() -> Unit): Unit =
        state(Interaction.SELECTED, block)

    /** Overrides applied while [Interaction.DISABLED] is active (highest precedence). */
    public fun disabled(block: StylePropsScope.() -> Unit): Unit =
        state(Interaction.DISABLED, block)

    /** Overrides applied while [Interaction.ERROR] is active. */
    public fun error(block: StylePropsScope.() -> Unit): Unit = state(Interaction.ERROR, block)
}

/**
 * A style (RFC §13.2): what a node looks like, in each interaction state. Styles are values: build
 * them once at the top level, combine them with [plus], apply them with [Modifier.style] or pass
 * them to unstyled components.
 *
 * ```
 * val Primary = style {
 *     background { Theme.colors.primary }; contentColor { Theme.colors.onPrimary }
 *     shape(RoundedCornerShape(20.dp)); padding(horizontal = 24.dp, vertical = 10.dp)
 *     pressed { scale(0.96f); overlay(0x29FFFFFF) }
 *     disabled { alpha(0.38f) }
 * }
 * val Small = style { padding(horizontal = 16.dp, vertical = 6.dp) }
 * ButtonBase(onClick = save, style = Primary + Small) { Text("Save") }
 * ```
 *
 * When several states hold, later ones in this order win: selected, error, hovered, focused,
 * focus-visible, dragged, pressed, disabled (so a disabled button never looks pressed).
 */
public class Style
internal constructor(
    internal val base: StyleProps,
    internal val states: Map<Int, StyleProps>,
) {
    /**
     * The base [TextStyle] this style sets, or `null` if none was configured (text styles do not
     * vary by interaction state in v1).
     *
     * Unstyled components read this alongside [contentColor] to supply `LocalTextStyle` to their
     * content. A style set from a lambda is read, untracked, on each access.
     */
    public val textStyle: TextStyle?
        get() = base.textStyle?.let { untrack(it) }

    /** This style, then [other] over it; state blocks merge property by property. */
    public operator fun plus(other: Style): Style {
        val merged = base.copy().also { it.overlay(other.base) }
        val mergedStates = HashMap<Int, StyleProps>()
        for ((flag, props) in states) mergedStates[flag] = props.copy()
        for ((flag, props) in other.states) {
            val existing = mergedStates[flag]
            if (existing == null) mergedStates[flag] = props.copy() else existing.overlay(props)
        }
        return Style(merged, mergedStates)
    }

    /** The properties in effect for [state] (an [Interaction.state]). */
    internal fun resolve(state: Int): StyleProps {
        if (state == 0 || states.isEmpty()) return base
        val out = base.copy()
        for (flag in PRECEDENCE) if (state and flag != 0) states[flag]?.let { out.overlay(it) }
        return out
    }

    /** What any state could set, so a phase that no block touches gets no binding at all. */
    internal val all: StyleProps by lazy {
        base.copy().also { all -> states.values.forEach { all.overlay(it) } }
    }

    internal val hasContentColor: Boolean =
        base.contentColor != null || states.values.any { it.contentColor != null }

    internal val hasStateDraw: Boolean = states.values.any { it.hasDraw }

    internal val hasStateGeometry: Boolean =
        states.values.any { it.shape != null || it.borderWidth != null }

    internal val hasStateLayer: Boolean = states.values.any { it.hasLayer }

    internal val hasStatePadding: Boolean = states.values.any { it.padding != null }

    internal val hasStateContentColor: Boolean = states.values.any { it.contentColor != null }

    public companion object {
        /** A style that sets nothing. */
        public val None: Style = Style(StyleProps(), emptyMap())

        private val PRECEDENCE =
            intArrayOf(
                Interaction.SELECTED,
                Interaction.ERROR,
                Interaction.HOVERED,
                Interaction.FOCUSED,
                Interaction.FOCUS_VISIBLE,
                Interaction.DRAGGED,
                Interaction.PRESSED,
                Interaction.DISABLED,
            )
    }
}

/** Builds an immutable [Style] using the [StyleScope] DSL (RFC §13.2). */
public fun style(block: StyleScope.() -> Unit): Style {
    val props = StyleProps()
    val states = HashMap<Int, StyleProps>()
    StyleScope(props, states).block()
    return Style(props, states)
}

private object UnspecifiedContentColorRead : Read<Int> {
    override val value: Int
        get() = Unspecified

    override fun peek(): Int = Unspecified
}

private class ConstContentColorRead(private val color: Int) : Read<Int> {
    override val value: Int
        get() = color

    override fun peek(): Int = color
}

/**
 * Returns a reactive [Read] of the ARGB content color this style resolves for [interaction]'s
 * current state (or base state when [interaction] is `null`), or [Unspecified] if no content color
 * is set.
 *
 * Used by unstyled components to supply `LocalContentColor` to their content. Creates a derived
 * computation scoped to the current owner when content color can vary; styles without a content
 * color return a shared constant read with zero allocations. Main-thread only.
 */
public fun Style.contentColor(interaction: Interaction?): Read<Int> {
    if (!hasContentColor) return UnspecifiedContentColorRead
    val baseCc = base.contentColor
    if ((interaction == null || !hasStateContentColor) && baseCc is ConstColor) {
        return ConstContentColorRead(baseCc.color)
    }
    return derived { resolve(interaction?.state ?: 0).contentColor?.invoke() ?: Unspecified }
}

internal class StyleModifier(
    outer: Modifier,
    private val style: Style,
    private val interaction: Interaction?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyStyle(node, env, style, interaction)
}

/**
 * Applies [style] at this position in the modifier chain (RFC §13.2), reacting to [interaction]'s
 * states (when non-null) and any dynamic color token lambdas.
 *
 * Properties apply in a fixed order matching CSS: shape, then background, overlay, and border, then
 * inner padding. At most one reactive binding is created per render phase that can actually change
 * (draw, layer, layout); static properties are written once at mount with zero bindings.
 *
 * When a state or token changes after the first frame, `background`, `overlay`, `alpha`, and
 * `elevation` spring with [MotionScheme.effects] while `scale` and `offset` spring with
 * [MotionScheme.spatial] (read once at mount from [LocalMotionScheme]); `border`, `shape`, and
 * `padding` update immediately without animation. Nothing animates on the first frame, and active
 * node animations are cancelled when the current owner disposes. Note that `contentColor` and
 * `textStyle` are not applied by this modifier directly—unstyled components provide them via
 * `LocalContentColor` and `LocalTextStyle`.
 */
public fun Modifier.style(style: Style, interaction: Interaction? = null): Modifier =
    StyleModifier(this, style, interaction)

/**
 * What a style's draw binding resolves to for one interaction state (value equality skips no-op
 * updates).
 */
private data class ResolvedDraw(
    val background: Int,
    val overlay: Int,
    val borderColor: Int,
    val shape: Shape,
    val borderWidth: Dp,
)

/**
 * What a style's layer binding resolves to for one interaction state (value equality skips no-op
 * updates).
 */
private data class ResolvedLayer(
    val alpha: Float,
    val scale: Float,
    val elevation: Float,
    val offsetX: Float,
    val offsetY: Float,
)

internal fun applyStyle(node: LNode, env: UiEnv, style: Style, interaction: Interaction?) {
    if (style === Style.None) return
    val all = style.all
    val base = style.base
    // A phase needs a binding only if a state block can change it (and something reports states),
    // or a base value reads a token; otherwise its values are written once, with no binding at all.
    val hasInteraction = interaction != null
    // Shape and border width switch per state in the draw phase too (no re-measure).
    val geometryDynamic = hasInteraction && style.hasStateGeometry
    val drawDynamic =
        (all.hasDraw && hasInteraction && style.hasStateDraw) ||
            !base.drawIsConstant ||
            geometryDynamic
    val layerDynamic = hasInteraction && style.hasStateLayer
    val paddingDynamic = hasInteraction && style.hasStatePadding
    val motion = if (drawDynamic || layerDynamic) LocalMotionScheme.current else null

    base.shape?.let { applyShape(node, env, it) }
    // A style is a surface at its place in the modifier chain: its background, overlay and shadow
    // cover what comes after it (`style(s).statusBarsPadding()` paints behind the status bar).
    val stage = node.anchorSurface()
    if (all.background != null) node.markBackground(stage)
    node.setShadowStage(stage)
    // Border width and shape are fixed at mount; its color may follow the states.
    val border =
        if (all.borderColor != null)
            applyBorder(
                node,
                env,
                (base.borderWidth ?: all.borderWidth ?: 1.dp).value,
                0,
                null,
                base.shape ?: Shape.Rectangle,
            )
        else null

    if (drawDynamic || layerDynamic) node.captureNodeOwner()
    if (drawDynamic) {
        // Draw phase: background, overlay, border color and (when states change them) shape and
        // border width, one binding.
        renderEffect({
            val p = style.resolve(interaction?.state ?: 0)
            ResolvedDraw(
                p.background?.invoke() ?: 0,
                p.overlay?.invoke() ?: 0,
                p.borderColor?.invoke() ?: 0,
                p.shape ?: Shape.Rectangle,
                p.borderWidth ?: base.borderWidth ?: all.borderWidth ?: 1.dp,
            )
        }) { v, prev ->
            // motion is non-null whenever drawDynamic is true.
            val effects = motion!!.effects
            node.animateBackground(v.background, effects)
            node.animateOverlay(v.overlay, effects)
            if (
                geometryDynamic &&
                    prev != null &&
                    (v.shape != prev.shape || v.borderWidth != prev.borderWidth)
            ) {
                applyShape(node, env, v.shape)
                if (border != null)
                    writeBorder(border, node, env, v.borderWidth.value, v.borderColor, v.shape)
            } else {
                border?.applyInt(LNode.SLOT_BORDER, v.borderColor)
            }
        }
    } else {
        base.background?.let { node.setBackgroundColor(it()) }
        base.overlay?.let { node.animateOverlay(it(), null) }
        base.borderColor?.let { border?.applyInt(LNode.SLOT_BORDER, it()) }
    }

    if (layerDynamic) {
        // Layer phase: alpha, scale, elevation and offset, one binding; nothing re-records or
        // re-measures.
        renderEffect({
            val p = style.resolve(interaction?.state ?: 0)
            val o = p.offset
            ResolvedLayer(
                alpha = p.alpha ?: 1f,
                scale = p.scale ?: 1f,
                elevation = env.px(p.elevation ?: 0.dp).toFloat(),
                offsetX = if (o == null) 0f else env.px(o[0]).toFloat(),
                offsetY = if (o == null) 0f else env.px(o[1]).toFloat(),
            )
        }) { v, prev ->
            // motion is non-null whenever layerDynamic is true.
            val m = motion!!
            node.animateLayer(
                v.alpha,
                v.scale,
                v.offsetX,
                v.offsetY,
                m.effects,
                m.spatial,
            )
            if (prev == null || prev.elevation != v.elevation)
                node.animateElevation(v.elevation, m.effects)
        }
    } else {
        val o = base.offset
        if (base.alpha != null || base.scale != null || o != null) {
            node.animateLayer(
                base.alpha ?: 1f,
                base.scale ?: 1f,
                if (o == null) 0f else env.px(o[0]).toFloat(),
                if (o == null) 0f else env.px(o[1]).toFloat(),
                null,
                null,
            )
        }
        base.elevation?.let { node.setElevation(env.px(it).toFloat()) }
    }

    if (paddingDynamic) {
        // Layout phase: logical start/end padding inside the background (added after the box is
        // established).
        val pad = node.addRelativeDynamicPadding()
        renderEffect({ style.resolve(interaction?.state ?: 0).padding }) { p, _ ->
            if (p == null) pad.set(0, 0, 0, 0)
            else pad.set(env.px(p[0]), env.px(p[1]), env.px(p[2]), env.px(p[3]))
        }
    } else {
        base.padding?.let { p ->
            node.addRelativePadding(env.px(p[0]), env.px(p[1]), env.px(p[2]), env.px(p[3]))
        }
    }

    if (drawDynamic || layerDynamic) onCleanup { node.cancelAnimations() }
}
