package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.isLiveProp
import crow.signals.currentOwner
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.IconNode
import crow.ui.node.SvgPath
import crow.ui.node.createPlatformIconNode
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds

/** Drawable symbol specification rendered by [Icon]. */
public sealed class Symbol {
    /** Human-readable identifier of this symbol (useful for debugging and logging). */
    public abstract val name: String
}

/**
 * One vector path layer of a [VectorSymbol]: SVG path data, filled or stroked, with per-layer
 * opacity (for example, duotone icons pair a translucent base layer with a solid accent layer).
 *
 * @param pathData SVG path command string (`M`, `L`, `C`, `A`, `Z`, …) in the symbol's viewport.
 * @param stroke Whether to stroke the path instead of filling it.
 * @param strokeWidth Stroke width in the symbol's viewport units.
 * @param opacity Layer opacity multiplier in `0f..1f`.
 * @param evenOdd Whether to use `Path.FillType.EVEN_ODD` instead of the default winding rule.
 */
public class SymbolLayer(
    public val pathData: String,
    public val stroke: Boolean = false,
    /** Stroke width in the symbol's viewport units. */
    public val strokeWidth: Float = 0f,
    public val opacity: Float = 1f,
    public val evenOdd: Boolean = false,
) {
    @Volatile private var parsed: DrawPath? = null

    /** The parsed path, built once per process on first draw. */
    internal fun path(): DrawPath =
        parsed
            ?: SvgPath.parse(pathData).also {
                if (evenOdd) it.setEvenOddFill(true)
                parsed = it
            }
}

/**
 * A vector symbol defined by one or more [SymbolLayer]s in a `[viewportWidth] × [viewportHeight]`
 * coordinate space (typically `24` or `960` units). Built-in symbol sets come from `crow-symbols`;
 * import third-party SVG icons with [svgSymbol].
 *
 * @param name Symbol name.
 * @param layers Ordered list of vector layers drawn bottom-to-top.
 * @param viewportWidth Width of the SVG coordinate viewport.
 * @param viewportHeight Height of the SVG coordinate viewport.
 * @param glyph Optional variable-font glyph drawn instead of `layers` when its font asset is
 *   packaged with the app.
 * @param autoMirrored Whether [Icon] flips this symbol horizontally in right-to-left layouts
 *   (directional arrows, chevrons, send, undo/redo, list icons).
 */
public class VectorSymbol(
    override val name: String,
    public val layers: List<SymbolLayer>,
    public val viewportWidth: Float = 24f,
    public val viewportHeight: Float = viewportWidth,
    /** The same symbol in a variable symbol font, drawn instead when the app ships that font. */
    public val glyph: SymbolGlyph? = null,
    /** Whether [Icon] mirrors this symbol horizontally when drawn in an RTL layout. */
    public val autoMirrored: Boolean = false,
) : Symbol() {
    /** A hundredth of the viewport: what weights and softness are measured in. */
    internal val unit: Float
        get() = maxOf(viewportWidth, viewportHeight) / 100f

    override fun toString(): String = "VectorSymbol($name)"
}

/**
 * Reference to a glyph in a variable symbol font packaged as an Android asset at `fontAsset` (for
 * example, `crow-symbols/rounded.ttf`, subset to used symbols by Crow's build).
 *
 * When the font asset is present, [Icon] renders the glyph directly with real, spring-animatable
 * variable-font axes ([SymbolStyle.fill], [SymbolStyle.weight], [SymbolStyle.grade], and optical
 * size); otherwise it falls back to the symbol's vector paths.
 *
 * @param fontAsset Asset path relative to `assets/`.
 * @param codepoint Unicode codepoint of the glyph in the font.
 */
public class SymbolGlyph(public val fontAsset: String, public val codepoint: Int)

/** A single filled path in a square viewport: how icon sets ship most symbols. */
public fun vectorSymbol(
    name: String,
    pathData: String,
    viewport: Float = 24f,
    glyph: SymbolGlyph? = null,
    autoMirrored: Boolean = false,
): VectorSymbol =
    VectorSymbol(
        name,
        listOf(SymbolLayer(pathData)),
        viewport,
        glyph = glyph,
        autoMirrored = autoMirrored,
    )

/**
 * A symbol from an SVG document: `path`, `circle`, `ellipse`, `rect` (with rounded corners),
 * `line`, `polyline` and `polygon`, filled or stroked as the SVG says (attributes on the root `svg`
 * are inherited, as Lucide, Tabler and Feather set them), in its `viewBox`. Icon sets in SVG import
 * without a converter; colors are replaced by the icon's tint.
 */
public fun svgSymbol(svg: String, name: String = "", autoMirrored: Boolean = false): VectorSymbol {
    val root = Regex("""<svg\b([^>]*)>""").find(svg)?.groupValues?.get(1) ?: ""
    val rootAttrs = attrs(root)
    val vb = rootAttrs["viewBox"]?.trim()?.split(Regex("[ ,]+"))?.mapNotNull { it.toFloatOrNull() }
    val vw = vb?.getOrNull(2) ?: rootAttrs["width"]?.toFloatOrNull() ?: 24f
    val vh = vb?.getOrNull(3) ?: rootAttrs["height"]?.toFloatOrNull() ?: vw
    val layers = ArrayList<SymbolLayer>()
    for (m in
        Regex("""<(path|circle|ellipse|rect|line|polyline|polygon)\b([^>]*)/?>""").findAll(svg)) {
        val a = rootAttrs + attrs(m.groupValues[2])
        val d =
            when (m.groupValues[1]) {
                "path" -> a["d"] ?: continue
                "circle" -> ellipse(a.f("cx"), a.f("cy"), a.f("r"), a.f("r"))
                "ellipse" -> ellipse(a.f("cx"), a.f("cy"), a.f("rx"), a.f("ry"))
                "rect" ->
                    rect(
                        a.f("x"),
                        a.f("y"),
                        a.f("width"),
                        a.f("height"),
                        a["rx"]?.toFloatOrNull() ?: a.f("ry"),
                        a["ry"]?.toFloatOrNull() ?: a.f("rx"),
                    )
                "line" -> "M${a.f("x1")},${a.f("y1")}L${a.f("x2")},${a.f("y2")}"
                "polyline" -> points(a["points"] ?: continue, close = false)
                else -> points(a["points"] ?: continue, close = true)
            }
        val stroke = a["stroke"].let { it != null && it != "none" }
        val fill = a["fill"].let { it == null || it != "none" }
        val opacity =
            (a["opacity"]?.toFloatOrNull() ?: 1f) *
                (a[if (stroke && !fill) "stroke-opacity" else "fill-opacity"]?.toFloatOrNull()
                    ?: 1f)
        if (fill) layers += SymbolLayer(d, opacity = opacity, evenOdd = a["fill-rule"] == "evenodd")
        if (stroke)
            layers +=
                SymbolLayer(
                    d,
                    stroke = true,
                    strokeWidth = a["stroke-width"]?.toFloatOrNull() ?: 1f,
                    opacity = opacity,
                )
    }
    require(layers.isNotEmpty()) {
        "No drawable shapes in the SVG${if (name.isEmpty()) "" else " \"$name\""}"
    }
    return VectorSymbol(name, layers, vw, vh, autoMirrored = autoMirrored)
}

private fun attrs(s: String): Map<String, String> =
    Regex("""([\w:-]+)\s*=\s*"([^"]*)"""").findAll(s).associate {
        it.groupValues[1] to it.groupValues[2]
    }

private fun Map<String, String>.f(key: String): Float = this[key]?.toFloatOrNull() ?: 0f

private fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float): String =
    "M${cx - rx},${cy}A$rx,$ry 0 1,0 ${cx + rx},${cy}A$rx,$ry 0 1,0 ${cx - rx},${cy}Z"

private fun rect(x: Float, y: Float, w: Float, h: Float, rxIn: Float, ryIn: Float): String {
    val rx = minOf(rxIn, w / 2f)
    val ry = minOf(ryIn, h / 2f)
    if (rx <= 0f || ry <= 0f) return "M$x,${y}H${x + w}V${y + h}H${x}Z"
    return "M${x + rx},${y}H${x + w - rx}A$rx,$ry 0 0,1 ${x + w},${y + ry}V${y + h - ry}A$rx,$ry 0 0,1 ${x + w - rx},${y + h}" +
        "H${x + rx}A$rx,$ry 0 0,1 $x,${y + h - ry}V${y + ry}A$rx,$ry 0 0,1 ${x + rx},${y}Z"
}

private fun points(p: String, close: Boolean): String {
    val n = p.trim().split(Regex("[ ,]+")).mapNotNull { it.toFloatOrNull() }
    val sb = StringBuilder()
    for (i in 0 until n.size / 2) sb.append(if (i == 0) 'M' else 'L')
        .append(n[i * 2])
        .append(',')
        .append(n[i * 2 + 1])
    if (close) sb.append('Z')
    return sb.toString()
}

/**
 * Optical and weight styling for [Icon] along standard variable-symbol axes (RFC §12 & §13):
 * `weight` (`100..700`), `fill` (`0..1`), and `grade` (`-50..200`), all spring-animated in place
 * when changed.
 *
 * Font-backed symbols support every axis natively; vector-only symbols emulate weights above `400`
 * by growing their outline and ignore `fill` and `grade`. When `soft` is `true`, corners are
 * rounded and strokes slightly plumped for a softer silhouette on any icon set.
 *
 * @param weight Stroke weight from `100` (thin) to `700` (bold); default `400` (regular).
 * @param fill Fill axis from `0` (outlined) to `1` (filled).
 * @param grade Fine emphasis from `-50` (dark backgrounds) to `200` without changing bounding size.
 * @param soft Whether to round corners and slightly thicken lines for a softer look.
 */
public data class SymbolStyle(
    val weight: Float = 400f,
    val fill: Float = 0f,
    val grade: Float = 0f,
    val soft: Boolean = false,
) {
    /** Common [SymbolStyle] presets. */
    public companion object {
        /** Default outlined regular weight (`400`). */
        public val Regular: SymbolStyle = SymbolStyle()

        /** Light weight (`300`). */
        public val Light: SymbolStyle = SymbolStyle(weight = 300f)

        /** Medium weight (`500`). */
        public val Medium: SymbolStyle = SymbolStyle(weight = 500f)

        /** Bold weight (`700`). */
        public val Bold: SymbolStyle = SymbolStyle(weight = 700f)

        /** Filled (`fill = 1f`), typical for selected tabs or active toggles. */
        public val Filled: SymbolStyle = SymbolStyle(fill = 1f)

        /** Crow's soft style: rounded corners and a slightly plumper line (`weight = 450f`). */
        public val Soft: SymbolStyle = SymbolStyle(weight = 450f, soft = true)
    }
}

/**
 * Built-in animation effects for [Icon]: one-shot (triggered on change) or continuous (while
 * active).
 */
public enum class SymbolEffect(internal val continuous: Boolean) {
    /** Hops up and settles: a tap acknowledged, a new message. */
    Bounce(false),
    /** Shakes side to side: an error, something needing attention. */
    Wiggle(false),
    /** One full turn: refresh, sync. */
    Spin(false),
    /** Fades in and out while active: recording, live. */
    Pulse(true),
    /** Gently grows and shrinks while active: listening, waiting. */
    Breathe(true),
}

/**
 * Draws [symbol] at [size], tinted with [tint] (defaulting to [LocalContentColor], or black if
 * none), in [style] (draw-phase updates only; RFC §8.4 & §12).
 *
 * Live parameters update and animate in place without remounting:
 * - [symbol]: switching symbols plays a spring replace transition (previous shrinks out while new
 *   springs in).
 * - [tint]: recolors in the draw phase.
 * - [style]: [SymbolStyle.weight], [SymbolStyle.fill], and [SymbolStyle.grade] animate on springs.
 * - [effect]: switching effects updates in place and resets prior effect transforms cleanly.
 * - [trigger]: for one-shot [effect]s, every change after mount replays the animation.
 * - [active]: for continuous [effect]s, loops while `true` and resets cleanly when `false`.
 *
 * [modifier], [size], and [contentDescription] are `@Once` and read at mount. Pass
 * `contentDescription = null` for decorative icons paired with a text label. Must be called on the
 * UI thread inside a `@Ui` scope; animations and bindings clean up with the enclosing owner.
 *
 * ```kotlin
 * Icon(if (liked) Symbols.Rounded.Favorite else Symbols.Outlined.Favorite, effect = SymbolEffect.Bounce, trigger = liked)
 * ```
 */
@Ui
public fun Icon(
    symbol: Symbol,
    @Once modifier: Modifier = Modifier,
    @Once size: Dp = 24.dp,
    tint: Int = Unspecified,
    style: SymbolStyle = SymbolStyle.Regular,
    effect: SymbolEffect? = null,
    trigger: Any? = null,
    active: Boolean = true,
    @Once contentDescription: String? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val env = scope.env
    val node = createPlatformIconNode(env, env.px(size.value), size.value)
    if (contentDescription != null) node.contentDescription = contentDescription
    emit(scope, node, modifier)
    val inherited = LocalContentColor.current
    val liveSymbol = isLiveProp(symbol)
    val liveStyle = isLiveProp(style)
    val owner = if (liveSymbol || liveStyle) currentOwner() else null

    // The symbol, with a spring-driven replace transition allocated lazily on first change.
    node.symbol = untrack { symbol } as? VectorSymbol
    if (liveSymbol) {
        var replace: Animatable? = null
        renderEffect({ symbol }) { s, prev ->
            if (prev != null && s !== prev) {
                node.previous = prev as? VectorSymbol
                val anim =
                    replace
                        ?: Animatable(1f, threshold = 0.004f).also { a ->
                            replace = a
                            if (owner == null || !owner.isDisposed) {
                                runWithOwner(owner) {
                                    renderEffect({ a.value }) { p, pPrev ->
                                        node.replace = p
                                        if (p >= 1f) node.previous = null
                                        if (pPrev != null && !node.neverMeasured) {
                                            node.invalidateDraw()
                                        }
                                    }
                                }
                            }
                        }
                anim.snapTo(0f)
                anim.animateTo(1f, ReplaceSpring)
            }
            node.symbol = s as? VectorSymbol
            if (prev != null && !node.neverMeasured) node.invalidateDraw()
        }
    }

    val initialTint = untrack { tint }
    if (isLiveProp(tint)) {
        node.tint =
            if (initialTint != Unspecified) initialTint
            else inherited?.peek() ?: 0xFF000000.toInt()
        renderEffect({ if (tint != Unspecified) tint else inherited?.value ?: 0xFF000000.toInt() }) {
            c,
            prev ->
            node.tint = c
            if (prev != null && !node.neverMeasured) node.invalidateDraw()
        }
    } else if (initialTint != Unspecified) {
        node.tint = initialTint
    } else if (inherited != null) {
        node.tint = inherited.peek()
        renderEffect({ inherited.value }) { c, prev ->
            node.tint = c
            if (prev != null && !node.neverMeasured) node.invalidateDraw()
        }
    } else {
        node.tint = 0xFF000000.toInt()
    }

    // Weight, fill and grade on springs (allocated lazily on first change so static icons pay
    // zero Animatables and zero effects).
    val initialStyle = untrack { style }
    if (initialStyle != SymbolStyle.Regular) {
        applySymbolStyle(
            node,
            initialStyle.weight,
            initialStyle.fill,
            initialStyle.grade,
            initialStyle.soft,
        )
    }
    if (liveStyle) {
        var weight: Animatable? = null
        var fill: Animatable? = null
        var grade: Animatable? = null
        var soft = initialStyle.soft
        renderEffect({ style }) { s, prev ->
            if (prev == null || s == prev) return@renderEffect
            soft = s.soft
            val wAnim =
                weight
                    ?: Animatable(prev.weight, threshold = 0.5f).also { w ->
                        val f = Animatable(prev.fill, threshold = 0.004f)
                        val g = Animatable(prev.grade, threshold = 0.5f)
                        weight = w
                        fill = f
                        grade = g
                        if (owner == null || !owner.isDisposed) {
                            runWithOwner(owner) {
                                renderEffect({ AxisValues(w.value, f.value, g.value, soft) }) {
                                    a,
                                    aPrev ->
                                    applySymbolStyle(node, a.weight, a.fill, a.grade, a.soft)
                                    if (aPrev != null && !node.neverMeasured) node.invalidateDraw()
                                }
                            }
                        }
                    }
            if (s.weight != prev.weight) wAnim.animateTo(s.weight, WeightSpring)
            if (s.fill != prev.fill) fill?.animateTo(s.fill, FillSpring)
            if (s.grade != prev.grade) grade?.animateTo(s.grade, WeightSpring)
            if (s.soft != prev.soft) {
                applySymbolStyle(
                    node,
                    wAnim.peek(),
                    fill?.peek() ?: s.fill,
                    grade?.peek() ?: s.grade,
                    s.soft,
                )
                if (!node.neverMeasured) node.invalidateDraw()
            }
        }
    }

    if (isLiveProp(effect) || untrack { effect } != null) {
        playEffect(node, { effect }, { trigger }, { active })
    }
}

private fun applySymbolStyle(
    node: IconNode,
    weight: Float,
    fill: Float,
    grade: Float,
    soft: Boolean,
) {
    node.axisWeight = weight
    node.axisFill = fill
    node.axisGrade = grade
    node.embolden = ((weight - 400f) / 300f).coerceAtLeast(0f) * 1.6f
    node.softness = if (soft) 3.2f else 0f
}

private data class AxisValues(
    val weight: Float,
    val fill: Float,
    val grade: Float,
    val soft: Boolean,
)

private val ReplaceSpring = Spring(320.milliseconds, bounce = 0.2f)
private val FillSpring = Spring(300.milliseconds)
private val WeightSpring = Spring(250.milliseconds)

/**
 * Drives [effect]'s transform on [node]: once per [trigger] change, or in a loop while [active].
 */
private fun playEffect(
    node: IconNode,
    effect: () -> SymbolEffect?,
    trigger: () -> Any?,
    active: () -> Boolean,
) {
    val t = Animatable(0f, threshold = 0.002f)

    fun reset() {
        node.effectScale = 1f
        node.effectLift = 0f
        node.effectRotation = 0f
        node.effectAlpha = 1f
    }

    fun apply(current: SymbolEffect?, k: Float) {
        reset()
        when (current) {
            SymbolEffect.Bounce -> {
                node.effectScale = 1f + 0.22f * sin(PI.toFloat() * k)
                node.effectLift = -0.12f * sin(PI.toFloat() * k)
            }
            SymbolEffect.Wiggle -> node.effectRotation = 16f * sin(k * 4f * PI.toFloat()) * (1f - k)
            SymbolEffect.Spin -> node.effectRotation = 360f * k
            SymbolEffect.Pulse ->
                node.effectAlpha = 0.35f + 0.65f * (0.5f + 0.5f * cos(2f * PI.toFloat() * k))
            SymbolEffect.Breathe -> node.effectScale = 1f + 0.08f * sin(2f * PI.toFloat() * k)
            null -> Unit
        }
        if (!node.neverMeasured) node.invalidateDraw()
    }

    fun loopContinuous(expected: SymbolEffect) {
        t.snapTo(0f)
        t.animateTo(1f, LoopSpring) { finished ->
            if (finished && untrack(effect) == expected && untrack(active)) {
                loopContinuous(expected)
            }
        }
    }

    renderEffect({ t.value }) { k, _ -> apply(untrack(effect), k) }

    renderEffect({ effect() }) { next, prev ->
        if (prev != null && next != prev) {
            t.snapTo(0f)
            reset()
            node.invalidateDraw()
        }
    }

    renderEffect({
        val cur = effect()
        if (cur != null && cur.continuous && active()) cur else null
    }) { running, prev ->
        if (running != null) {
            loopContinuous(running)
        } else if (prev != null) {
            t.snapTo(0f)
            reset()
            node.invalidateDraw()
        }
    }

    // The trigger's value at mount doesn't play the effect; every later change does (to null too).
    var mounted = false
    renderEffect({ trigger() }) { value, prev ->
        if (!mounted) {
            mounted = true
            return@renderEffect
        }
        if (value == prev) return@renderEffect
        val cur = untrack(effect)
        if (cur == null || cur.continuous) return@renderEffect
        t.snapTo(0f)
        t.animateTo(1f, if (cur == SymbolEffect.Spin) SpinSpring else OnceSpring)
    }
}

private val OnceSpring = Spring(520.milliseconds)
private val SpinSpring = Spring(650.milliseconds)
private val LoopSpring = Spring(1400.milliseconds)
