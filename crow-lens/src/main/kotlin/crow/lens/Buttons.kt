package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.GlassShadow
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Shape
import crow.ui.dp
import crow.ui.glass
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.size

/** Visual variants for [Button]: restrained shadcn variants plus tactile Liquid Glass chrome. */
public enum class ButtonVariant {
    /** Filled with the primary accent for main actions. */
    Default,
    /** Soft neutral-tinted fill for secondary actions. */
    Secondary,
    /** Crisp hairline border on transparent background. */
    Outline,
    /** Borderless action that reveals a subtle fill when pressed. */
    Ghost,
    /** Inline text action styled like a link. */
    Link,
    /** Filled destructive crimson for irreversible actions. */
    Destructive,
    /** Tactile Liquid Glass pill floating over scrolling content. */
    Glass,
    /** Accent-tinted Liquid Glass pill for primary floating actions. */
    GlassProminent,
}

/**
 * Touch-friendly [Button] sizes tuned for Android ergonomics (44 dp medium target). Lens's shape
 * rule: an icon-only button is a circle; a button with text gets rounded corners, never semicircle
 * ends.
 */
public enum class ButtonSize(
    internal val height: Dp,
    internal val padding: Dp,
    internal val round: Boolean = false,
    internal val corner: Dp = 0.dp,
    internal val gap: Dp = 8.dp,
) {
    Sm(32.dp, 12.dp, corner = LensRadius.sm, gap = 6.dp),
    Md(44.dp, 20.dp, corner = LensRadius.md, gap = 8.dp),
    Lg(52.dp, 24.dp, corner = LensRadius.lg, gap = 10.dp),
    /** A round icon button as tall as [Md]. */
    Icon(44.dp, 0.dp, round = true, gap = 8.dp),
    /**
     * A compact round icon button for dense rows, such as a message's actions (48 dp touch target).
     */
    IconSm(36.dp, 0.dp, round = true, gap = 6.dp),
    /** A round icon button as tall as [Lg], for a screen's main floating action. */
    IconLg(52.dp, 0.dp, round = true, gap = 10.dp),
}

/** Circle for icon-only sizes, rounded corners for text. */
internal val ButtonSize.shape: Shape
    get() = if (round) CircleShape else ContinuousCornerShape(corner)

/**
 * Lens's button styles; combine to customize (`ButtonDefaults.style(Default, Md) + style { … }`).
 */
public object ButtonDefaults {
    /**
     * The style of [variant] at [size]: colors read the theme live; pressed dims and shrinks a
     * little.
     */
    public fun style(variant: ButtonVariant, size: ButtonSize): Style {
        val shape = size.shape
        val text =
            if (size == ButtonSize.Sm)
                Lens.typography.subheadline.copy(fontWeight = crow.ui.FontWeight.SemiBold)
            else Lens.typography.headline
        return style {
            shape(shape)
            if (variant != ButtonVariant.Link) padding(horizontal = size.padding)
            textStyle(text)
            when (variant) {
                ButtonVariant.Default -> {
                    background { Lens.colors.accent }
                    contentColor { Lens.colors.onAccent }
                }
                ButtonVariant.Secondary -> {
                    background { (Lens.colors.accent and 0x00FFFFFF) or 0x26000000 }
                    contentColor { Lens.colors.accent }
                }
                ButtonVariant.Outline -> {
                    border(1.dp) { Lens.colors.separator }
                    contentColor { Lens.colors.label }
                }
                ButtonVariant.Ghost -> contentColor { Lens.colors.accent }
                ButtonVariant.Link -> contentColor { Lens.colors.accent }
                ButtonVariant.Destructive -> {
                    background { Lens.colors.red }
                    contentColor(0xFFFFFFFF.toInt())
                }
                ButtonVariant.Glass -> contentColor { Lens.colors.label }
                ButtonVariant.GlassProminent -> contentColor { Lens.colors.onAccent }
            }
            pressed {
                when (variant) {
                    ButtonVariant.Ghost -> background { Lens.colors.tertiaryFill }
                    ButtonVariant.Link -> alpha(0.5f)
                    // Glass reacts with its own swell and highlight.
                    ButtonVariant.Glass,
                    ButtonVariant.GlassProminent -> {}
                    else -> {
                        alpha(0.82f)
                        scale(0.97f)
                    }
                }
            }
            disabled {
                when (variant) {
                    // Faded, a filled button's label sinks into its own colour; a grey one reads
                    // as off and its label stays legible.
                    ButtonVariant.Default,
                    ButtonVariant.Secondary,
                    ButtonVariant.Destructive -> {
                        background { Lens.colors.tertiaryFill }
                        contentColor { Lens.colors.tertiaryLabel }
                    }
                    else -> alpha(0.38f)
                }
            }
        }
    }

    /** The glass a glass variant draws: interactive, tinted with the accent when prominent. */
    public fun glass(variant: ButtonVariant): GlassStyle =
        if (variant == ButtonVariant.GlassProminent) {
            LensGlass.prominent(Lens.colors.accent)
        } else {
            Lens.glass.control
        }
}

/**
 * A Lens button combining shadcn variants ([ButtonVariant.Default], `Secondary`, `Outline`,
 * `Ghost`, `Link`, `Destructive`) with selective tactile Liquid Glass pills (`Glass`,
 * `GlassProminent`), built strictly on core's unstyled [ButtonBase] (semantics, focus, and disabled
 * state come from core). Children are laid out in a centered horizontal row with a size-scaled gap
 * (`6 dp` / `8 dp` / `10 dp`), so `Button { Icon(...); Text("Save") }` works directly.
 *
 * ```
 * Button(onClick = { save() }) { Text("Save") }
 * Button(onClick = { share() }, variant = ButtonVariant.Glass, size = ButtonSize.Icon) { Text("↑") }
 * ```
 */
@Ui
public fun Button(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once variant: ButtonVariant = ButtonVariant.Default,
    @Once size: ButtonSize = ButtonSize.Md,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val sized =
        (if (size.round) modifier.size(size.height) else modifier.height(size.height))
            .minimumTouchTarget()
    val glassy = variant == ButtonVariant.Glass || variant == ButtonVariant.GlassProminent
    val shaped =
        if (glassy) {
            sized.glass(
                style = {
                    val base = ButtonDefaults.glass(variant)
                    if (enabled) base else base.copy(interactive = false)
                },
                shape = size.shape,
            )
        } else {
            sized
        }
    ButtonBase(onClick, shaped, ButtonDefaults.style(variant, size), enabled, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(size.gap, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

/** Tactile Liquid Glass presets reserved for floating bars, sheets, popovers, and pill actions. */
public object LensGlass {
    /** Floating chrome over scrolling content: toolbars, floating bars, and tab capsules. */
    public val Chrome: GlassStyle =
        GlassStyle.Regular.copy(
            blur = 1.dp,
            diffusion = 0.7f,
            refractionHeight = 20.dp,
            refractionAmount = 32.dp,
            saturation = 1.5f,
            // Over a light page the glass is a touch lighter than the page, never a gray patch.
            tint = 0x88FBFBFB.toInt(),
            rim = 0x66FFFFFF,
            fresnel = 0.12f,
            outline = 0x4F000000,
            innerShadow = GlassShadow(elevation = 14.dp, color = 0x04000000),
            shadow = GlassShadow(color = 0x0D000000),
            interactive = true,
        )

    /**
     * [Chrome] for dark themes: smoked instead of milky, so white labels stay legible on it. Shows
     * every gray and color beneath as iOS 27's dark toolbar buttons do.
     */
    public val ChromeDark: GlassStyle =
        Chrome.copy(
            saturation = 1.38f,
            tint = 0x64525252,
            lift = 0.6f,
            outline = DarkOutline,
            innerShadow = null,
        )

    /** Tactile interactive controls: pill actions, sliding indicators, and steppers. */
    public val Control: GlassStyle = Chrome.copy(refractionHeight = 14.dp, refractionAmount = 22.dp)

    /** [Control] for dark themes, smoked like [ChromeDark]. */
    public val ControlDark: GlassStyle =
        ChromeDark.copy(refractionHeight = 14.dp, refractionAmount = 22.dp)

    /**
     * Light-mode frosted overlays (menus, popovers, dialogs, toasts): close to white with the
     * colors beneath glowing through, a hairline edge and a wide, faint shadow, after iOS 27's
     * menus.
     */
    public val Panel: GlassStyle =
        GlassStyle.Frosted.copy(
            blur = 22.dp,
            diffusion = 0.5f,
            refractionHeight = 16.dp,
            refractionAmount = 20.dp,
            saturation = 1.9f,
            tint = 0xC4FFFFFF.toInt(),
            rim = 0x80FFFFFF.toInt(),
            outline = 0x4F000000,
            innerShadow = Chrome.innerShadow,
            shadow = PanelShadow,
        )

    /**
     * [Panel] for dark themes, after iOS 27's popovers: smoked glass that stays darker than
     * [ChromeDark] over bright pages, with a dark fallback frost.
     */
    public val PanelDark: GlassStyle =
        Panel.copy(
            saturation = 1.42f,
            tint = 0xA0323232.toInt(),
            lift = 1.48f,
            rim = 0x40FFFFFF,
            fresnel = Chrome.fresnel,
            outline = DarkOutline,
            innerShadow = null,
            fallback = 0xEB1E1E20.toInt(),
        )

    /** Clear refractive tactile lens used while dragging thumbs or selection pills. */
    public val Lens: GlassStyle = GlassStyle.Lens.copy(interactive = true)

    /** Glass tinted with [accent] for prominent floating actions. */
    public fun prominent(accent: Int): GlassStyle =
        Control.copy(
            tint = (accent and 0x00FFFFFF) or 0xEB000000.toInt(),
            outline = 0,
            innerShadow = null,
            fallback = (accent and 0x00FFFFFF) or 0xEB000000.toInt(),
        )
}

/** Where dark glass meets the page at its sides, as on iOS 27. */
private const val DarkOutline = 0x8C000000.toInt()

/** Panels float higher than controls: their shadow spreads further and is fainter for it. */
private val PanelShadow = GlassShadow(elevation = 30.dp, color = 0x4A000000)

/** Adapts software-rendering / pre-Android-12 frost [GlassStyle.fallback] to match dark mode. */
internal fun GlassStyle.forTheme(dark: Boolean): GlassStyle =
    if (dark) copy(fallback = 0xEB27272A.toInt()) else this
