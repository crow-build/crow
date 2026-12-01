package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.ui.Box
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.Shape
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.shadow
import kotlin.math.ln

/**
 * Returns the Material 3 `on*` content color paired with [backgroundColor] in this scheme, or
 * [Unspecified] if [backgroundColor] does not match a known container role.
 *
 * Read inside a tracked scope (such as a `derived` or style lambda) so theme switches re-evaluate
 * the pairing automatically.
 */
public fun ColorScheme.contentColorFor(backgroundColor: Int): Int =
    when (backgroundColor) {
        primary -> onPrimary
        primaryContainer -> onPrimaryContainer
        secondary -> onSecondary
        secondaryContainer -> onSecondaryContainer
        tertiary -> onTertiary
        tertiaryContainer -> onTertiaryContainer
        background -> onBackground
        error -> onError
        errorContainer -> onErrorContainer
        surface,
        surfaceDim,
        surfaceBright,
        surfaceContainerLowest,
        surfaceContainerLow,
        surfaceContainer,
        surfaceContainerHigh,
        surfaceContainerHighest -> onSurface
        surfaceVariant -> onSurfaceVariant
        inverseSurface -> inverseOnSurface
        primaryFixed,
        primaryFixedDim -> onPrimaryFixed
        secondaryFixed,
        secondaryFixedDim -> onSecondaryFixed
        tertiaryFixed,
        tertiaryFixedDim -> onTertiaryFixed
        else -> Unspecified
    }

/**
 * Computes Material 3's tonal surface color at [elevation] by compositing [ColorScheme.surfaceTint]
 * (which defaults to `primary`) over [ColorScheme.surface] with the spec's logarithmic alpha curve:
 * `alpha = (4.5 * ln(elevation + 1) + 2) / 100`.
 *
 * Returns [ColorScheme.surface] unchanged when [elevation] is `0.dp` or negative. Read inside a
 * tracked scope so theme switches recompute the elevated surface color automatically.
 */
public fun ColorScheme.surfaceColorAtElevation(elevation: Dp): Int {
    if (elevation.value <= 0f) return surface
    val alpha = ((4.5f * ln(elevation.value + 1f)) + 2f) / 100f
    return compositeOver(surfaceTint.withAlpha(alpha.coerceIn(0f, 1f)), surface)
}

/** Standard Porter-Duff source-over compositing of ARGB [foreground] over ARGB [background]. */
internal fun compositeOver(foreground: Int, background: Int): Int {
    val fgA = ((foreground ushr 24) and 0xFF) / 255f
    if (fgA <= 0f) return background
    if (fgA >= 1f) return foreground
    val bgA = ((background ushr 24) and 0xFF) / 255f
    val outA = fgA + bgA * (1f - fgA)
    if (outA <= 0f) return 0
    val invFg = 1f - fgA
    fun blend(fgC: Int, bgC: Int): Int =
        (((fgC * fgA + bgC * bgA * invFg) / outA) + 0.5f).toInt().coerceIn(0, 255)
    val r = blend((foreground ushr 16) and 0xFF, (background ushr 16) and 0xFF)
    val g = blend((foreground ushr 8) and 0xFF, (background ushr 8) and 0xFF)
    val b = blend(foreground and 0xFF, background and 0xFF)
    val a = (outA * 255f + 0.5f).toInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * A Material 3 surface: the fundamental building block for sheets, cards, dialogs and screen
 * containers. Paints [color] in [shape], applies [tonalElevation] (when [color] resolves to
 * `MaterialTheme.colorScheme.surface`) and [shadowElevation], clips children to [shape] when
 * non-rectangular, and provides [LocalContentColor] to [content] so nested text and icons take the
 * paired foreground color automatically.
 *
 * Both [color] and [contentColor] are live and default to [Unspecified], which resolves to
 * `MaterialTheme.colorScheme.surface` and its matching `on*` role reactively (falling back to the
 * enclosing [LocalContentColor] or `onSurface` for custom colors) — switching the [ColorScheme] in
 * place recolors the surface and its content in the draw phase without remounting.
 *
 * @param modifier Modifier applied to the surface container (`@Once`).
 * @param shape Outline shape for background, shadow, and clipping (`@Once`).
 * @param color Container ARGB color, or [Unspecified] to follow `MaterialTheme.colorScheme.surface`
 *   (live).
 * @param contentColor Foreground ARGB color provided via [LocalContentColor], or [Unspecified] to
 *   derive via [contentColorFor] (live).
 * @param tonalElevation Tonal tint elevation applied when [color] matches `surface` (`@Once`).
 * @param shadowElevation Drop shadow elevation cast in [shape] (`@Once`).
 * @param content Child content rendered inside the surface.
 */
@Ui
public fun Surface(
    @Once modifier: Modifier = Modifier,
    @Once shape: Shape = RectangleShape,
    color: Int = Unspecified,
    contentColor: Int = Unspecified,
    @Once tonalElevation: Dp = 0.dp,
    @Once shadowElevation: Dp = 0.dp,
    content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val parentContent = LocalContentColor.current
    val resolvedBg: Read<Int> = derived {
        val base = if (color == Unspecified) scheme.surface else color
        if (tonalElevation.value > 0f && base == scheme.surface) {
            scheme.surfaceColorAtElevation(tonalElevation)
        } else {
            base
        }
    }
    val resolvedContent: Read<Int> = derived {
        if (contentColor != Unspecified) {
            contentColor
        } else {
            val base = if (color == Unspecified) scheme.surface else color
            val matched = scheme.contentColorFor(base)
            if (matched != Unspecified) matched else (parentContent?.value ?: scheme.onSurface)
        }
    }
    val surfaceModifier =
        modifier
            .then(
                if (shadowElevation.value > 0f) Modifier.shadow(shadowElevation, shape)
                else Modifier
            )
            .background(resolvedBg.value, shape)
            .then(if (shape != RectangleShape) Modifier.clip(shape) else Modifier)
    Box(surfaceModifier) {
        LocalContentColor(resolvedContent) {
            content()
        }
    }
}

/** Default values for [HorizontalDivider] from the Material 3 spec. */
public object DividerDefaults {
    /** Default divider thickness (1 dp). */
    public val Thickness: Dp = 1.dp

    /**
     * Default divider color (`outlineVariant`). Read inside a tracked scope to follow theme
     * switches.
     */
    public val color: Int
        get() = MaterialTheme.colorScheme.outlineVariant
}

/**
 * A Material 3 horizontal divider: a thin line separating items in a list or sections on a screen.
 * Defaults to [DividerDefaults.Thickness] (1 dp) and `MaterialTheme.colorScheme.outlineVariant`
 * (reactive to theme switches). Add horizontal padding on [modifier] for an inset divider.
 */
@Ui
public fun HorizontalDivider(
    @Once modifier: Modifier = Modifier,
    @Once thickness: Dp = DividerDefaults.Thickness,
    color: Int = Unspecified,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .fillMaxWidth()
            .height(thickness)
            .background(if (color == Unspecified) scheme.outlineVariant else color)
    )
}
