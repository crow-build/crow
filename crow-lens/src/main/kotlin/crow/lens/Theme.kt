package crow.lens

import crow.color.ColorContrast
import crow.color.toOklch
import crow.motion.Spring
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.style.LocalMotionScheme
import crow.style.MotionScheme
import crow.ui.FontWeight
import crow.ui.GlassStyle
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.TextStyle
import crow.ui.dp
import crow.ui.systemDarkTheme
import kotlin.time.Duration.Companion.milliseconds

/**
 * Lens's color tokens for Crow's opinionated Android-native **shadcn × tactile Liquid Glass**
 * design system: restrained neutral Zinc surfaces with crisp hairline borders, paired with
 * shadcn-style semantic roles (`background`, `foreground`, `card`, `primary`, `muted`, `border`,
 * `ring`, …) and layered foreground/fill hierarchy (`label`, `secondaryLabel`, `fill`, …).
 *
 * Every property is computed from two signals ([dark] and [accent]), so switching themes or accents
 * recolors only the nodes that read them, live, with zero remounts.
 */
public class LensColors
internal constructor(private val darkRead: Read<Boolean>, private val accentRead: Read<Int>) {
    private val adaptedAccent: Read<Int> = derived {
        val raw = accentRead.value
        val worstSurface =
            if (darkRead.value) DARK_SECONDARY_BACKGROUND else LIGHT_SECONDARY_BACKGROUND
        ColorContrast.ensureContrast(raw, worstSurface, ColorContrast.WCAG_AA)
    }

    private val adaptedOnAccent: Read<Int> = derived {
        val bg = adaptedAccent.value
        if (ColorContrast.wcagRatio(DARK_INK, bg) >= ColorContrast.wcagRatio(LIGHT_INK, bg))
            DARK_INK
        else LIGHT_INK
    }

    public val dark: Boolean
        get() = darkRead.value

    /**
     * Interactive accent for primary buttons, focus borders, active tabs, and links.
     *
     * Returns the caller's accent with its OKLCH lightness adapted (darkened in light mode,
     * lightened in dark mode, preserving hue and in-gamut chroma via
     * [ColorContrast.ensureContrast]) just enough to reach WCAG AA (`>= 4.5:1`) on every Lens text
     * surface (`background`, `secondaryBackground`, `groupedBackground`,
     * `secondaryGroupedBackground`). Computed once per `(accent, dark)` change via a cached
     * `derived` read.
     */
    public val accent: Int
        get() = adaptedAccent.value

    /**
     * Foreground ink on [accent]: near-black (`#09090B`) or pure white (`#FFFFFF`), chosen for the
     * higher WCAG 2.1 contrast ratio against the adapted [accent] (`>= 4.5:1` for every accent in
     * both modes). Computed once per `(accent, dark)` change.
     */
    public val onAccent: Int
        get() = adaptedOnAccent.value

    // Restrained Zinc neutral surface hierarchy.
    public val background: Int
        get() = if (dark) DARK_BACKGROUND else LIGHT_BACKGROUND

    public val secondaryBackground: Int
        get() = if (dark) DARK_SECONDARY_BACKGROUND else LIGHT_SECONDARY_BACKGROUND

    public val tertiaryBackground: Int
        get() = if (dark) 0xFF27272A.toInt() else 0xFFFFFFFF.toInt()

    public val groupedBackground: Int
        get() = if (dark) DARK_BACKGROUND else 0xFFFAFAFA.toInt()

    public val secondaryGroupedBackground: Int
        get() = if (dark) DARK_SECONDARY_BACKGROUND else LIGHT_BACKGROUND

    // Layered neutral foregrounds: primary, secondary, tertiary, quaternary.
    public val label: Int
        get() = if (dark) 0xFFFAFAFA.toInt() else DARK_INK

    public val secondaryLabel: Int
        get() = if (dark) 0xFFA1A1AA.toInt() else 0xFF52525B.toInt()

    /**
     * Low-emphasis foreground for disabled controls, inactive ticks, grabbers, and decorative
     * chrome (exempt from WCAG normal-text contrast minimums). Use [secondaryLabel] for essential
     * captions, placeholders, helper text, and timestamps.
     */
    public val tertiaryLabel: Int
        get() = if (dark) 0xFF71717A.toInt() else 0xFFA1A1AA.toInt()

    /**
     * Subtlest foreground for disabled or purely decorative marks (exempt from WCAG normal-text
     * contrast minimums). Use [secondaryLabel] for any essential readable text.
     */
    public val quaternaryLabel: Int
        get() = if (dark) 0xFF3F3F46.toInt() else 0xFFD4D4D8.toInt()

    // Translucent neutral fills for controls sitting above surfaces.
    public val fill: Int
        get() = if (dark) 0x5271717A else 0x2971717A

    public val secondaryFill: Int
        get() = if (dark) 0x3D71717A else 0x1F71717A

    public val tertiaryFill: Int
        get() = if (dark) 0x2971717A else 0x1471717A

    /** Crisp hairline divider and card border color. */
    public val separator: Int
        get() = if (dark) 0xFF27272A.toInt() else 0xFFE4E4E7.toInt()

    // Semantic status accents (Tailwind 700 in light mode for >= 4.5:1 on all text surfaces).
    public val red: Int
        get() = if (dark) 0xFFEF4444.toInt() else 0xFFC81E1E.toInt()

    public val green: Int
        get() = if (dark) 0xFF22C55E.toInt() else 0xFF15803D.toInt()

    public val orange: Int
        get() = if (dark) 0xFFF97316.toInt() else 0xFFC2410C.toInt()

    public val gray: Int
        get() = 0xFF71717A.toInt()

    // shadcn semantic aliases mapped directly onto the Zinc surface/foreground hierarchy.
    public val foreground: Int
        get() = label

    public val card: Int
        get() = secondaryGroupedBackground

    public val muted: Int
        get() = tertiaryFill

    public val mutedForeground: Int
        get() = secondaryLabel

    public val primary: Int
        get() = accent

    public val primaryForeground: Int
        get() = onAccent

    public val secondary: Int
        get() = secondaryFill

    public val secondaryForeground: Int
        get() = label

    public val destructive: Int
        get() = red

    public val border: Int
        get() = separator

    public val ring: Int
        get() = (accent and 0x00FFFFFF) or 0x80000000.toInt()

    public companion object {
        /** Restrained neutral Zinc accent (high-contrast monochrome shadcn look). */
        public const val Zinc: Int = 0xFF18181B.toInt()
        /** Deep cool Slate accent. */
        public const val Slate: Int = 0xFF0F172A.toInt()
        /** Crisp interactive blue accent. */
        public const val Blue: Int = 0xFF2563EB.toInt()
        public const val Indigo: Int = 0xFF4F46E5.toInt()
        public const val Purple: Int = 0xFF7C3AED.toInt()
        public const val Pink: Int = 0xFFE11D48.toInt()
        public const val Teal: Int = 0xFF0D9488.toInt()
        public const val Mint: Int = 0xFF10B981.toInt()

        /**
         * A Lens accent from any [seed] color, such as the wallpaper's
         * (`crow.ui.wallpaperColor()`): the seed's hue at the lightness and chroma Lens's own
         * accents use. Material You takes the wallpaper's colors nearly as they are and tints every
         * surface with them; Lens keeps its neutral surfaces and only borrows the hue, pulled into
         * OKLCH lightness 0.52..0.66 and chroma 0.12..0.22 (the built-in accents span 0.51..0.70
         * and 0.10..0.25), so a muddy or neon seed still makes a clean accent. A nearly gray seed
         * (chroma < 0.035) has no hue worth keeping and gives [Zinc]. Contrast is still ensured per
         * mode by [accent].
         */
        public fun fromSeed(seed: Int): Int {
            val lch = seed.toOklch()
            if (lch.c < SEED_MIN_CHROMA) return Zinc
            val shaped = lch.withLightness(lch.l.coerceIn(SEED_MIN_L, SEED_MAX_L))
            val chroma =
                lch.c.coerceIn(SEED_MIN_C, SEED_MAX_C).coerceAtMost(shaped.maxInGamutChroma())
            return shaped.withChroma(chroma).withAlpha(1f).toArgb()
        }

        private const val SEED_MIN_CHROMA = 0.035f
        private const val SEED_MIN_L = 0.52f
        private const val SEED_MAX_L = 0.66f
        private const val SEED_MIN_C = 0.12f
        private const val SEED_MAX_C = 0.22f

        private const val LIGHT_BACKGROUND: Int = 0xFFFFFFFF.toInt()
        private const val LIGHT_SECONDARY_BACKGROUND: Int = 0xFFF4F4F5.toInt()
        private const val DARK_BACKGROUND: Int = 0xFF09090B.toInt()
        private const val DARK_SECONDARY_BACKGROUND: Int = 0xFF18181B.toInt()
        private const val LIGHT_INK: Int = 0xFFFFFFFF.toInt()
        private const val DARK_INK: Int = 0xFF09090B.toInt()
    }
}

internal fun luminance(color: Int): Float = ColorContrast.relativeLuminance(color).toFloat()

/**
 * Lens's type scale in scalable `sp` units so Android's system font scale applies automatically.
 * Text colors are inherited from [LocalContentColor], not baked into the style.
 *
 * Titles are tracked tighter as they grow, since a face spaced for reading looks loose when large.
 * Reading sizes keep the font's own spacing, which also keeps their text on the fast measuring
 * path. Every line height is a whole number of sp, about 1.5 times the size for reading and closer
 * for titles, so text of different sizes keeps one rhythm.
 */
public class LensTypography(
    public val largeTitle: TextStyle = type(32f, 38f, FontWeight.Bold, tracking = -0.7f),
    public val title1: TextStyle = type(26f, 32f, FontWeight.Bold, tracking = -0.5f),
    public val title2: TextStyle = type(22f, 28f, FontWeight.SemiBold, tracking = -0.35f),
    public val title3: TextStyle = type(19f, 25f, FontWeight.SemiBold, tracking = -0.2f),
    public val headline: TextStyle = type(16f, 22f, FontWeight.SemiBold),
    public val body: TextStyle = type(16f, 24f),
    public val callout: TextStyle = type(15f, 22f),
    public val subheadline: TextStyle = type(14f, 20f),
    public val footnote: TextStyle = type(13f, 18f),
    public val caption1: TextStyle = type(12f, 16f),
    public val caption2: TextStyle = type(11f, 14f),
)

private fun type(
    size: Float,
    lineHeight: Float,
    weight: FontWeight = FontWeight.Normal,
    tracking: Float = Float.NaN,
): TextStyle =
    TextStyle(
        fontSizeSp = size,
        fontWeight = weight,
        lineHeightSp = lineHeight,
        letterSpacingSp = tracking,
    )

/**
 * Lens's corner radii (dp), the only corners Lens components use. A text control's corner is about
 * a third of its height ([ButtonSize.Sm] 32 dp → [sm], [ButtonSize.Md] 44 dp → [md],
 * [ButtonSize.Lg] 52 dp → [lg]): soft, yet short of half, so text never sits between semicircle
 * ends. Icon-only controls are circles, and bars, fields and tracks are [LensShape.Capsule]. Nested
 * surfaces stay concentric: an inner radius is the outer minus the inset ([concentric]).
 */
public object LensRadius {
    /** Small badges and chips. */
    public val xs: crow.ui.Dp = 8.dp
    public val sm: crow.ui.Dp = 11.dp
    public val md: crow.ui.Dp = 16.dp
    public val lg: crow.ui.Dp = 22.dp
    public val xl: crow.ui.Dp = 28.dp
    public val xxl: crow.ui.Dp = 34.dp

    /**
     * Sheets inset 8 dp from the screen edge: close to a phone display's own corner, so the sheet
     * reads as concentric with the screen.
     */
    public val sheet: crow.ui.Dp = 38.dp

    /** Computes a radius concentric with [outer] for content inset by [inset]. */
    public fun concentric(outer: crow.ui.Dp, inset: crow.ui.Dp): crow.ui.Dp =
        crow.ui.Dp(maxOf(0f, outer.value - inset.value))
}

/** Lens's named shapes, for surfaces whose ends should be fully round at any length. */
public object LensShape {
    /**
     * Fully round ends (a radius of half the shorter side). Only for bars, fields, tracks, switches
     * and grabbers; a button with text uses a [LensRadius] corner and an icon-only button is a
     * circle.
     */
    // Not CircleShape: that fills an oval on a non-square box. Renderers clamp a corner to half
    // the shorter side, so an oversized radius gives round ends at any length.
    public val Capsule: crow.ui.Shape = crow.ui.RoundedCornerShape(999.dp)
}

/** Tactile spring presets tuned for responsive 120 Hz Android interactions. */
public object LensMotion {
    /** Critically damped: drawers, sheets, and layout transitions. */
    public val smooth: Spring = Spring(350.milliseconds)

    /** Quick with subtle settle: toggles, tabs, and selection indicators. */
    public val snappy: Spring = Spring(250.milliseconds, bounce = 0.15f)

    /** Expressive settle: popovers and tactile highlights. */
    public val bouncy: Spring = Spring(400.milliseconds, bounce = 0.3f)
}

/**
 * How Lens's floating glass looks, picked once for the whole app (a user setting, like iOS's Liquid
 * Glass "Clear"/"Tinted" choice). It changes chrome and controls (bars, toolbar and glass buttons,
 * tab pills, field accessories); overlay panels (menus, dialogs, toasts) stay frosted so their text
 * stays legible.
 */
public enum class LensGlassAppearance {
    /** Refractive Liquid Glass: the default. */
    Liquid,

    /** Blurred, tinted frost: calmer, and the most legible over busy content. */
    Frosted,

    /** Nearly clear glass with a light rim: content shows through the most. */
    Clear,
}

/**
 * The theme's glass styles, read like `Lens.glass.chrome` inside a `glass(style = { … })` lambda so
 * a change of [appearance] or dark mode restyles the surface in place.
 */
public class LensGlassStyles
internal constructor(private val appearanceRead: Read<LensGlassAppearance>) {
    /** The [LensGlassAppearance] picked in [LensTheme]. */
    public val appearance: LensGlassAppearance
        get() = appearanceRead.value

    /** Floating chrome over scrolling content: bars, toolbar buttons, title pills, composers. */
    public val chrome: GlassStyle
        get() = resolve(if (Lens.colors.dark) LensGlass.ChromeDark else LensGlass.Chrome)

    /** Tactile controls: glass buttons, sliding indicators, steppers. */
    public val control: GlassStyle
        get() = resolve(if (Lens.colors.dark) LensGlass.ControlDark else LensGlass.Control)

    private fun resolve(liquid: GlassStyle): GlassStyle {
        val dark = Lens.colors.dark
        return when (appearance) {
            LensGlassAppearance.Liquid -> liquid.forTheme(dark)
            LensGlassAppearance.Frosted ->
                (if (dark) LensGlass.PanelDark else LensGlass.Panel).copy(interactive = true)
            LensGlassAppearance.Clear -> GlassStyle.Clear.copy(interactive = true).forTheme(dark)
        }
    }
}

private val LocalLensColors: Context<LensColors?> = contextOf(null)
private val LocalLensTypography: Context<LensTypography> = contextOf(LensTypography())
private val LocalLensGlass: Context<LensGlassStyles?> = contextOf(null)

/**
 * The Lens theme in effect, read like `Lens.colors.accent` (inside style lambdas so styles track
 * live).
 */
public object Lens {
    public val colors: LensColors
        get() = LocalLensColors.current ?: DefaultColors

    public val typography: LensTypography
        get() = LocalLensTypography.current

    /** The theme's glass, following the [LensGlassAppearance] picked in [LensTheme]. */
    public val glass: LensGlassStyles
        get() = LocalLensGlass.current ?: DefaultGlass

    private val DefaultColors by lazy { LensColors(derived { false }, derived { LensColors.Blue }) }
    private val DefaultGlass by lazy { LensGlassStyles(derived { LensGlassAppearance.Liquid }) }
}

/**
 * Provides the Lens theme (**shadcn × tactile Liquid Glass** for Android) to [content]: restrained
 * neutral Zinc surfaces with crisp hairline borders, live [dark] mode and [accent] tinting,
 * responsive springs, and [LensColors.foreground] as the default content color. [glass] picks how
 * every floating glass surface looks; apps that offer the choice pass the user's setting here.
 */
@Ui
public fun LensTheme(
    dark: Boolean = systemDarkTheme().value,
    accent: Int = LensColors.Blue,
    typography: LensTypography = LensTypography(),
    glass: LensGlassAppearance = LensGlassAppearance.Liquid,
    content: @Ui () -> Unit,
) {
    val colors = LensColors(derived { dark }, derived { accent })
    val glassStyles = LensGlassStyles(derived { glass })
    val label: Read<Int> = derived { colors.label }
    // Tint text selection handles and highlight softly with the active accent.
    val selection: Read<crow.ui.TextSelectionColors> = derived {
        crow.ui.TextSelectionColors(colors.accent, (colors.accent and 0x00FFFFFF) or 0x40000000)
    }
    LocalLensColors(colors) {
        LocalLensGlass(glassStyles) {
            LocalLensTypography(typography) {
                LocalMotionScheme(MotionScheme.Standard) {
                    crow.runtime.LocalNavTransition(crow.ui.CupertinoSlideTransition()) {
                        LocalContentColor(label) {
                            crow.ui.LocalTextSelectionColors(selection) {
                                LocalTextStyle(typography.body) { content() }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Lens navigation transition presets built on `crow-ui`'s neutral spatial transition primitives.
 */
public object LensTransitions {
    /** Horizontal parallax slide with leading-edge shadow, dim scrim, and edge-swipe back. */
    public fun slide(): crow.ui.SpatialNavTransition = crow.ui.CupertinoSlideTransition()

    /** Multi-depth receding stacked cards with vertical pull-down dismiss. */
    public fun cardStack(visibleDepth: Int = 3): crow.ui.SpatialNavTransition =
        crow.ui.StackedCardsTransition(visibleDepth = visibleDepth)

    /** Z-axis depth zoom transition. */
    public fun depthZoom(): crow.ui.SpatialNavTransition = crow.ui.DepthZoomTransition()
}
