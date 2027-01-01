package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.PlatformGlassSurface
import crow.ui.node.anchorSurface
import crow.ui.node.attachPlatformBalloonGlass
import crow.ui.node.attachPlatformGlass
import crow.ui.node.attachPlatformGlassGroup
import crow.ui.node.attachPlatformScrollEdge
import crow.ui.node.morphPlatformGlass
import crow.ui.node.setGlassStage
import crow.ui.node.updatePlatformGlassStyle

/** The soft shadow under a glass surface. */
public data class GlassShadow(
    /** How high the surface floats: the shadow's spread. */
    val elevation: Dp = 12.dp,
    /**
     * The shadow's color; its alpha is its strength (the platform scales it down further, about 5×
     * for the key light).
     */
    val color: Int = 0x99000000.toInt(),
)

/** Which way a glass surface's edge bends what's beneath it (see [GlassStyle.refraction]). */
public enum class GlassRefraction {
    /**
     * A dome: the edge shows what's further in, pulled outward. The usual look of bars and buttons.
     */
    Inward,

    /**
     * A lip: the edge shows what's just outside the glass, folded back in and split into colors.
     * The look of a clear lens gliding over a control, such as the held selection of a tab bar.
     * [GlassStyle.refractionHeight] is the lip's width and [GlassStyle.refractionAmount] how far
     * out it reaches at most; [GlassStyle.dispersion] smears the light into a spectrum along the
     * edge. One shape only: in a [GlassGroup] it bends inward. Android 13+.
     */
    Outward,
}

/**
 * How a glass surface looks (docs/proposal/LENS.md §2.2). The defaults are Liquid Glass's regular
 * look for chrome: a light blur, a strong lens at the rim, vibrancy, a thin lit rim and a soft
 * shadow. Value equality: an equal style changes nothing, a different one rebuilds the effect once.
 */
public data class GlassStyle(
    /** Blur of what's beneath. */
    val blur: Dp = 3.dp,
    /** How far in from the edge the lens bends what's beneath. */
    val refractionHeight: Dp = 18.dp,
    /** How far what's beneath is pulled inward at the very edge. */
    val refractionAmount: Dp = 28.dp,
    /** 0 for a flat lens at the rim, up to 1 for a domed surface (round buttons, pills). */
    val depth: Float = 0f,
    /** Chromatic dispersion at the rim, 0 for none (costs two extra samples per pixel). */
    val dispersion: Float = 0f,
    /** Vibrancy: saturation applied after the blur. */
    val saturation: Float = 1.25f,
    /** Mixed over the glass (ARGB); its alpha is how much. */
    val tint: Int = 0x14FFFFFF,
    /** The specular rim (ARGB); its alpha is its strength. */
    val rim: Int = 0x99FFFFFF.toInt(),
    /** Width of the specular rim highlight stroke. */
    val rimWidth: Dp = 1.dp,
    /** Direction the light comes from, in degrees (0 from the right, 90 from below). */
    val lightAngle: Float = 45f,
    /** Brightening in a thin band at the edge, where glass reflects more (0 to about 0.6). */
    val fresnel: Float = 0.35f,
    /** Optional drop shadow under the glass surface, or `null` for none. */
    val shadow: GlassShadow? = GlassShadow(),
    /**
     * What's drawn where the platform can't blur (before Android 12, software rendering): an almost
     * opaque frost.
     */
    val fallback: Int = 0xEBF4F4F7.toInt(),
    /**
     * Reacts to touch as iOS glass does: the pressed shape swells on a bouncy spring, thickens,
     * gathers a highlight under the finger, and stretches toward a dragging finger. Taps still go
     * to whatever is clickable on or under it.
     */
    val interactive: Boolean = false,
    /** Apple's continuous (squircle-like) corners instead of circular arcs. */
    val continuousCorners: Boolean = true,
    /** Which way the edge bends what's beneath. */
    val refraction: GlassRefraction = GlassRefraction.Inward,
    /**
     * A hairline at the very edge (ARGB) that sets the glass off from what it lies on; over a plain
     * background it is nearly all there is to see. Even all around [GlassRefraction.Outward] glass;
     * around other glass its alpha is what the upright sides get, and the top and bottom, which
     * [rim] lights, get a quarter of it, or none if the glass is dark. Android 13+.
     */
    val outline: Int = 0,
    /**
     * How much of the light is scattered wide, 0 for none up to 1: a second, much wider blur
     * ([diffusionRadius]) mixed over the picture. Large shapes beneath stay readable through the
     * glass while small busy detail calms down, so labels on it stay legible without heavy frost.
     */
    val diffusion: Float = 0f,
    /** How far [diffusion] scatters the light. */
    val diffusionRadius: Dp = 20.dp,
    /**
     * The shade the glass's own edge casts into it, most from the top, or `null` for none: it makes
     * a clear lens look as thick as it bends, and gives glass over a plain background some depth.
     * [GlassShadow.elevation] is how far in it reaches. Android 13+.
     */
    val innerShadow: GlassShadow? = null,
    /**
     * Brightens what's beneath before [tint] goes over it: black by this much more (0.6 is 60 %),
     * lighter parts by less and white not at all, every color keeping its hue. Smoked glass needs
     * it to stay close to black over a black page and still let a picture through: a tint alone
     * grays the black as much as it dims the picture. 0 for none.
     */
    val lift: Float = 0f,
) {
    /** Built-in [GlassStyle] presets. */
    public companion object {
        /** Liquid Glass's regular look: chrome over content (bars, toolbars, buttons). */
        public val Regular: GlassStyle = GlassStyle()

        /** The clear look: nearly no blur, a strong lens, for media-rich backgrounds. */
        public val Clear: GlassStyle =
            GlassStyle(
                blur = 0.5f.dp,
                saturation = 1.1f,
                tint = 0x00000000,
                fresnel = 0.2f,
                outline = 0x4F000000,
                shadow = null,
            )

        /** A frosted material: heavy blur, a gentle lens, more tint (sheets, panels). */
        public val Frosted: GlassStyle =
            GlassStyle(
                blur = 18.dp,
                refractionHeight = 12.dp,
                refractionAmount = 12.dp,
                saturation = 1.4f,
                tint = 0x33FFFFFF,
            )

        /**
         * A domed, dispersive lens with no blur (it magnifies what's beneath, sharp): round buttons
         * and the selection blob of a segmented control.
         */
        public val Lens: GlassStyle =
            GlassStyle(
                blur = 0.dp,
                depth = 0.35f,
                dispersion = 0.08f,
                refractionHeight = 24.dp,
                refractionAmount = 36.dp,
            )
    }
}

/**
 * Reactive luminance tracker for a glass surface (sampled periodically by the host window only
 * while content beneath changes). Pass an instance to [Modifier.glass] or [Modifier.balloonGlass]
 * and color foreground content from [prefersDarkContent] so labels and icons stay legible over both
 * light and dark content.
 *
 * ```kotlin
 * val tone = GlassTone()
 * Box(Modifier.glass(shape = CircleShape, tone = tone)) {
 *     LocalContentColor(derived { if (tone.prefersDarkContent.value) 0xE6000000.toInt() else 0xFFFFFFFF.toInt() }) { Icon(…) }
 * }
 * ```
 *
 * Inside [LocalSurfaceTone] (when the background luminance is known and uniform), [Modifier.glass]
 * computes the toned luminance immediately without window sampling. Both [luminance] and
 * [prefersDarkContent] are external signals updated on the UI thread.
 *
 * @param initialLuminance Starting luminance estimate in `0f..1f` (`0f` = black, `1f` = white).
 */
public class GlassTone(initialLuminance: Float = 0.5f) {
    private val lum = crow.signals.externalSignal(initialLuminance)
    private val dark = crow.signals.externalSignal(initialLuminance > 0.5f)

    /** The glass's luminance as it looks (what's beneath under its tint), 0 black to 1 white. */
    public val luminance: crow.signals.Read<Float>
        get() = lum

    /**
     * Whether dark content reads best on the glass now. It switches above 0.6 and back below 0.45,
     * so content over a mid-tone doesn't flicker as it scrolls.
     */
    public val prefersDarkContent: crow.signals.Read<Boolean>
        get() = dark

    /** Sets a known tone outright (no hysteresis: nothing was showing before). */
    internal fun snap(value: Float) {
        lum.value = value
        dark.value = value > 0.5f
    }

    internal fun update(value: Float) {
        lum.value = value
        if (value > 0.6f) dark.value = true else if (value < 0.45f) dark.value = false
    }
}

/**
 * The luminance (0 to 1) of the background below, where it's known and even (a solid sheet, a plain
 * screen): glass inside takes its tone from it instead of sampling. Null (the default): sample.
 */
public val LocalSurfaceTone: Context<Float?> = contextOf(null)

/** The group a glass surface belongs to, set while its [GlassGroup]'s content is built. */
public class GlassGroupHandle internal constructor() {
    internal var surface: PlatformGlassSurface? = null
}

private val LocalGlassGroup: Context<GlassGroupHandle?> = contextOf(null)

private fun isDarkGlassStyle(style: GlassStyle): Boolean {
    val c = crow.ui.node.GlassSurface.frostColor(style)
    val lum =
        (0.2126f * (c shr 16 and 0xFF) + 0.7152f * (c shr 8 and 0xFF) + 0.0722f * (c and 0xFF)) /
            255f
    return lum < 0.5f
}

/**
 * Re-seeds [tone] when the host's dark/light configuration changes (unless [LocalSurfaceTone] pins
 * a known background luminance) so glass foreground ink never stays inverted before PixelCopy runs.
 */
private fun bindGlassToneThemeSync(env: UiEnv, tone: GlassTone?) {
    if (tone == null || untrack { LocalSurfaceTone.current } != null) return
    val hostDarkRead = env.appHost?.config?.isDarkTheme
    renderEffect({
        (if (hostDarkRead?.value == true) 1 else 0) or (if (env.systemDark.value) 2 else 0)
    }) { bits, prev ->
        if (prev != null && bits != prev) {
            val dark = if ((bits and 1) != (prev and 1)) (bits and 1) != 0 else (bits and 2) != 0
            tone.snap(if (dark) 0.15f else 0.9f)
        }
    }
}

/** Where a [Modifier.glass] `morph` block says how its shape is drawn. */
public class GlassMorphScope internal constructor() {
    /** Horizontal scale of the shape about its center. */
    public var scaleX: Float = 1f

    /** Vertical scale of the shape about its center. */
    public var scaleY: Float = 1f

    /** How far right (px) the scaled shape is drawn from its place. */
    public var translationX: Float = 0f

    /** How far down (px) the scaled shape is drawn from its place. */
    public var translationY: Float = 0f

    /**
     * Radius (px) of all four corners as drawn, at most half the drawn shape's shorter side; `NaN`
     * keeps the shape's own corners. A shape growing out of another one goes from that one's
     * corners to its own with it.
     */
    public var cornerRadius: Float = Float.NaN

    private var lastScaleX = 1f
    private var lastScaleY = 1f
    private var lastX = 0f
    private var lastY = 0f
    private var lastRadius = Float.NaN
    private var version = 0

    /**
     * Runs [block] from the shape at rest; returns a number that differs whenever the result does.
     */
    internal fun evaluate(block: GlassMorphScope.() -> Unit): Int {
        scaleX = 1f
        scaleY = 1f
        translationX = 0f
        translationY = 0f
        cornerRadius = Float.NaN
        block()
        if (
            scaleX != lastScaleX ||
                scaleY != lastScaleY ||
                translationX != lastX ||
                translationY != lastY ||
                // Bits, so that NaN equals NaN.
                cornerRadius.toRawBits() != lastRadius.toRawBits()
        ) {
            lastScaleX = scaleX
            lastScaleY = scaleY
            lastX = translationX
            lastY = translationY
            lastRadius = cornerRadius
            version = (version + 1) and 0x7F // small, so boxing it allocates nothing
        }
        return version
    }
}

/** Follows [morph], if there is one, for as long as the calling owner lives. */
private fun bindGlassMorph(node: LNode, env: UiEnv, morph: (GlassMorphScope.() -> Unit)?) {
    if (morph == null) return
    val scope = GlassMorphScope()
    renderEffect({ scope.evaluate(morph) }) { version, prev ->
        if (version != prev) morphPlatformGlass(node, env, scope)
    }
}

internal class GlassModifier(
    outer: Modifier,
    private val style: GlassStyle,
    private val styleProvider: (() -> GlassStyle)?,
    private val shape: Shape,
    private val id: Any?,
    private val tone: GlassTone?,
    private val morph: (GlassMorphScope.() -> Unit)?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val stage = node.anchorSurface()
        node.setGlassStage(stage)
        val group = untrack { LocalGlassGroup.current }?.surface
        val initialStyle = styleProvider?.let { untrack(it) } ?: style
        val detach = attachPlatformGlass(node, env, initialStyle, shape, id, tone, group)
        bindGlassToneThemeSync(env, tone)
        bindGlassMorph(node, env, morph)
        if (styleProvider != null) {
            renderEffect(styleProvider) { next, prev ->
                if (prev != null) {
                    updatePlatformGlassStyle(node, next)
                    if (
                        tone != null &&
                            untrack { LocalSurfaceTone.current } == null &&
                            isDarkGlassStyle(next) != isDarkGlassStyle(prev)
                    ) {
                        tone.snap(if (isDarkGlassStyle(next)) 0.15f else 0.9f)
                    }
                }
            }
        }
        onCleanup(detach)
    }
}

/**
 * Makes this node a Liquid Glass surface in [shape]: whatever the app drew beneath it is bent at
 * its rim like a lens, lightly blurred, made more vivid, tinted and lit by a specular rim whose
 * light follows the device's tilt, and the node's own children (icons, labels) sit on top. There is
 * nothing to wire: no source modifier, no backdrop object; the renderer knows what lies beneath,
 * including content scrolling under it.
 *
 * Inside a [GlassGroup], the surface is one of the group's shapes: it melts into neighbours closer
 * than the group's spacing, and moving or resizing it morphs it. An [id] carries a shape across
 * states: when a surface leaves and another with the same id appears in the same group, the new one
 * grows out of the old one's shape (a button becoming its menu). A [tone] reports how light the
 * glass looks where it is, so what's on it can stay legible (see [GlassTone]).
 *
 * ```
 * Box(Modifier.size(64.dp).glass(GlassStyle.Lens.copy(interactive = true), CircleShape)) { Text("+") }
 * ```
 *
 * Android 13+: the full effect in one shader pass after the blur. Android 12: blur, vibrancy, tint
 * and rim, without the lens or merging. Older versions and software rendering: a frosted fill and
 * the rim. Video in a `SurfaceView` isn't part of the app's drawing and shows as the frosted fill.
 *
 * Glass with no blur, like a lens, shows other glass beneath it as it is; blurred glass shows it as
 * a frosted fill.
 *
 * A [morph] block scales the shape about its center, moves it and rounds its corners with no
 * layout, tracked like a `graphicsLayer` block: a control that swells while held drives it from its
 * own animation, and scales what's on the glass by the same amount; a menu grows out of its button.
 * It replaces how [GlassStyle.interactive] glass answers touch: no swell, no pull, no glow.
 * (Scaling the node itself with `graphicsLayer` would turn the glass to frost.)
 */
public fun Modifier.glass(
    style: GlassStyle = GlassStyle.Regular,
    shape: Shape = RoundedCornerShape(24.dp),
    id: Any? = null,
    tone: GlassTone? = null,
    morph: (GlassMorphScope.() -> Unit)? = null,
): Modifier = GlassModifier(this, style, null, shape, id, tone, morph)

/**
 * Reactive overload of [Modifier.glass] whose [style] lambda is tracked on the render lane and
 * updates the surface's shader, blur, tint, rim, and shadow in place with zero remounting whenever
 * any signal read inside [style] changes (such as theme dark/light mode, accent color, or preset
 * switching).
 */
public fun Modifier.glass(
    style: () -> GlassStyle,
    shape: Shape = RoundedCornerShape(24.dp),
    id: Any? = null,
    tone: GlassTone? = null,
    morph: (GlassMorphScope.() -> Unit)? = null,
): Modifier = GlassModifier(this, GlassStyle.Regular, style, shape, id, tone, morph)

internal class BalloonGlassModifier(
    outer: Modifier,
    private val scope: BalloonScope,
    private val style: GlassStyle,
    private val styleProvider: (() -> GlassStyle)?,
    private val tone: GlassTone?,
    private val morph: (GlassMorphScope.() -> Unit)?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val initialStyle = styleProvider?.let { untrack(it) } ?: style
        val detach = attachPlatformBalloonGlass(node, env, scope, initialStyle, tone)
        bindGlassToneThemeSync(env, tone)
        bindGlassMorph(node, env, morph)
        if (styleProvider != null) {
            renderEffect(styleProvider) { next, prev ->
                if (prev != null) {
                    updatePlatformGlassStyle(node, next)
                    if (
                        tone != null &&
                            untrack { LocalSurfaceTone.current } == null &&
                            isDarkGlassStyle(next) != isDarkGlassStyle(prev)
                    ) {
                        tone.snap(if (isDarkGlassStyle(next)) 0.15f else 0.9f)
                    }
                }
            }
        }
        onCleanup(detach)
    }
}

/**
 * Makes a balloon (on [BalloonBase]) Liquid Glass: its body and its arrow are one glass shape, so
 * the arrow refracts, catches the rim light and casts the shadow with the body, and slides along
 * the edge as the balloon shifts. Put it on the balloon's content box. A [morph] block scales,
 * moves and rounds the body ([GlassMorphScope]); the arrow stays where it points, so a body that
 * grows out of it has to keep touching it.
 */
public fun Modifier.balloonGlass(
    scope: BalloonScope,
    style: GlassStyle = GlassStyle.Regular,
    tone: GlassTone? = null,
    morph: (GlassMorphScope.() -> Unit)? = null,
): Modifier = BalloonGlassModifier(this, scope, style, null, tone, morph)

/**
 * Reactive overload of [Modifier.balloonGlass] that updates the balloon's glass appearance in place
 * whenever any signal read inside [style] changes.
 */
public fun Modifier.balloonGlass(
    scope: BalloonScope,
    style: () -> GlassStyle,
    tone: GlassTone? = null,
    morph: (GlassMorphScope.() -> Unit)? = null,
): Modifier = BalloonGlassModifier(this, scope, GlassStyle.Regular, style, tone, morph)

/**
 * Which edge of a bar content scrolls under—the edge where [Modifier.scrollEdgeEffect] is
 * strongest.
 */
public enum class ScrollEdge {
    /** Top edge (for top app bars). */
    Top,

    /** Bottom edge (for bottom navigation or toolbars). */
    Bottom,
}

internal class ScrollEdgeModifier(
    outer: Modifier,
    private val edge: ScrollEdge,
    private val color: () -> Int,
    private val blur: Dp,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val owner = currentOwner()
        val resolvedColor: () -> Int = {
            if (owner != null && !owner.isDisposed) runWithOwner(owner) { untrack(color) }
            else untrack(color)
        }
        val detach = attachPlatformScrollEdge(node, env, edge, resolvedColor, blur)
        // The edge reads its color as it draws; a new one (the theme turned dark) has to ask for
        // that.
        renderEffect(color) { _, previous -> if (previous != null) node.invalidateDraw() }
        onCleanup(detach)
    }
}

/**
 * iOS 26's scroll edge effect behind a bar: content scrolling under this node is blurred toward its
 * [edge] and dissolves into [color] (the screen's background; tracked, so it follows the theme),
 * instead of meeting a hard bar. Put it on the bar's background, sized to the bar (status bar
 * included for a top bar), and fade it in with `graphicsLayer { alpha }` once content is under the
 * bar. Below Android 12 only the color fades.
 */
public fun Modifier.scrollEdgeEffect(
    edge: ScrollEdge = ScrollEdge.Top,
    blur: Dp = 10.dp,
    color: () -> Int,
): Modifier = ScrollEdgeModifier(this, edge, color, blur)

internal class GlassGroupModifier(
    outer: Modifier,
    private val handle: GlassGroupHandle,
    private val style: GlassStyle,
    private val styleProvider: (() -> GlassStyle)?,
    private val spacing: Dp,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val initialStyle = styleProvider?.let { untrack(it) } ?: style
        val detach = attachPlatformGlassGroup(node, env, handle, initialStyle, spacing)
        if (styleProvider != null) {
            renderEffect(styleProvider) { next, prev ->
                if (prev != null) updatePlatformGlassStyle(node, next)
            }
        }
        onCleanup(detach)
    }
}

/**
 * A container whose glass surfaces are drawn together, as Apple's `GlassEffectContainer`: in one
 * pass with one blur (cheaper than separate surfaces), joined by a smooth union so surfaces closer
 * than [spacing] melt into each other like liquid, and morphing on springs when they move, resize,
 * appear or leave (a removed surface shrinks away; one appearing with the `id` of one that left
 * grows out of it). The group's [style] is the look of all its surfaces; theirs give only their
 * shapes. Lay out the members as usual inside [content]:
 * ```
 * GlassGroup(spacing = 20.dp) {
 *     Row(horizontalArrangement = Arrangement.spacedBy(if (expanded) 8.dp else 40.dp)) {
 *         Box(Modifier.size(56.dp).glass(shape = CircleShape)) { … }
 *         Box(Modifier.size(56.dp).glass(shape = CircleShape)) { … }   // melts into the first when close
 *     }
 * }
 * ```
 *
 * Below Android 13 surfaces in a group draw on their own, unmerged.
 */
@Ui
public fun GlassGroup(
    @Once modifier: Modifier = Modifier,
    @Once style: GlassStyle = GlassStyle.Regular,
    @Once spacing: Dp = 16.dp,
    content: @Ui () -> Unit,
) {
    val handle = GlassGroupHandle()
    Box(modifier.then(GlassGroupModifier(Modifier, handle, style, null, spacing))) {
        LocalGlassGroup(handle) { content() }
    }
}

/**
 * Reactive overload of [GlassGroup] whose [style] lambda is tracked on the render lane and updates
 * the group's shared blur, refraction, tint, rim, and shadow in place whenever any signal read
 * inside [style] changes.
 */
@Ui
public fun GlassGroup(
    @Once style: () -> GlassStyle,
    @Once modifier: Modifier = Modifier,
    @Once spacing: Dp = 16.dp,
    content: @Ui () -> Unit,
) {
    val handle = GlassGroupHandle()
    Box(modifier.then(GlassGroupModifier(Modifier, handle, GlassStyle.Regular, style, spacing))) {
        LocalGlassGroup(handle) { content() }
    }
}
