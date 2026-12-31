package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.liveProp
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.LocalMotionScheme
import crow.style.MotionScheme
import crow.ui.FontWeight
import crow.ui.LocalContentColor
import crow.ui.LocalIndication
import crow.ui.LocalTextStyle
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.TextStyle
import crow.ui.dp
import crow.ui.systemDarkTheme

/**
 * Material 3's full set of 48 color roles. Every role is backed by a reactive signal, so switching
 * schemes in place via [applyFrom] (for dark mode, dynamic color, or contrast changes) recolors
 * only the bindings that read a changed role without remounting the UI tree.
 *
 * Baseline values come from the Material 3 specification: use [lightColorScheme] and
 * [darkColorScheme] for the two static baselines, or `dynamicLightColorScheme` /
 * `dynamicDarkColorScheme` to read the device's wallpaper palette on Android 12+.
 *
 * All colors are packed 32-bit ARGB integers (`0xAARRGGBB`). Read properties inside a tracked scope
 * (such as a style lambda, `derived`, or binding) so theme switches update automatically.
 */
public class ColorScheme(
    primary: Int,
    onPrimary: Int,
    primaryContainer: Int,
    onPrimaryContainer: Int,
    inversePrimary: Int,
    secondary: Int,
    onSecondary: Int,
    secondaryContainer: Int,
    onSecondaryContainer: Int,
    tertiary: Int,
    onTertiary: Int,
    tertiaryContainer: Int,
    onTertiaryContainer: Int,
    background: Int,
    onBackground: Int,
    surface: Int,
    onSurface: Int,
    surfaceVariant: Int,
    onSurfaceVariant: Int,
    surfaceTint: Int,
    inverseSurface: Int,
    inverseOnSurface: Int,
    error: Int,
    onError: Int,
    errorContainer: Int,
    onErrorContainer: Int,
    outline: Int,
    outlineVariant: Int,
    scrim: Int,
    surfaceBright: Int,
    surfaceDim: Int,
    surfaceContainer: Int,
    surfaceContainerHigh: Int,
    surfaceContainerHighest: Int,
    surfaceContainerLow: Int,
    surfaceContainerLowest: Int,
    primaryFixed: Int,
    primaryFixedDim: Int,
    onPrimaryFixed: Int,
    onPrimaryFixedVariant: Int,
    secondaryFixed: Int,
    secondaryFixedDim: Int,
    onSecondaryFixed: Int,
    onSecondaryFixedVariant: Int,
    tertiaryFixed: Int,
    tertiaryFixedDim: Int,
    onTertiaryFixed: Int,
    onTertiaryFixedVariant: Int,
) {
    /**
     * Key accent color used for prominent components such as filled buttons, FABs, and active
     * states.
     */
    public var primary: Int by signal(primary)
        private set

    /** Content color used for text and icons drawn on top of [primary]. */
    public var onPrimary: Int by signal(onPrimary)
        private set

    /** Tonal container color paired with [primary] for less prominent accent fills. */
    public var primaryContainer: Int by signal(primaryContainer)
        private set

    /** Content color used for text and icons drawn on top of [primaryContainer]. */
    public var onPrimaryContainer: Int by signal(onPrimaryContainer)
        private set

    /** Accent color used on [inverseSurface] containers such as snackbar actions. */
    public var inversePrimary: Int by signal(inversePrimary)
        private set

    /**
     * Supporting accent color used for less prominent interactive elements such as filter chips.
     */
    public var secondary: Int by signal(secondary)
        private set

    /** Content color used for text and icons drawn on top of [secondary]. */
    public var onSecondary: Int by signal(onSecondary)
        private set

    /**
     * Tonal container color paired with [secondary], such as tonal buttons and navigation
     * indicators.
     */
    public var secondaryContainer: Int by signal(secondaryContainer)
        private set

    /** Content color used for text and icons drawn on top of [secondaryContainer]. */
    public var onSecondaryContainer: Int by signal(onSecondaryContainer)
        private set

    /**
     * Contrasting accent color used to balance primary and secondary colors or highlight input
     * elements.
     */
    public var tertiary: Int by signal(tertiary)
        private set

    /** Content color used for text and icons drawn on top of [tertiary]. */
    public var onTertiary: Int by signal(onTertiary)
        private set

    /** Tonal container color paired with [tertiary]. */
    public var tertiaryContainer: Int by signal(tertiaryContainer)
        private set

    /** Content color used for text and icons drawn on top of [tertiaryContainer]. */
    public var onTertiaryContainer: Int by signal(onTertiaryContainer)
        private set

    /** Background color behind scrollable content (matches [surface] in baseline Material 3). */
    public var background: Int by signal(background)
        private set

    /** Content color used for text and icons drawn on top of [background]. */
    public var onBackground: Int by signal(onBackground)
        private set

    /** Default surface color for screens, sheets, and base containers. */
    public var surface: Int by signal(surface)
        private set

    /** Primary content color used for text and icons drawn on top of [surface] roles. */
    public var onSurface: Int by signal(onSurface)
        private set

    /** Legacy surface variant role for subtle distinction from [surface]. */
    public var surfaceVariant: Int by signal(surfaceVariant)
        private set

    /** Lower-emphasis content color for supporting text, icons, and inactive navigation labels. */
    public var onSurfaceVariant: Int by signal(onSurfaceVariant)
        private set

    /** Tint color composited over [surface] by [surfaceColorAtElevation] for tonal elevation. */
    public var surfaceTint: Int by signal(surfaceTint)
        private set

    /** High-contrast inverted surface color used for snackbars and plain tooltips. */
    public var inverseSurface: Int by signal(inverseSurface)
        private set

    /** Content color used for text and icons drawn on top of [inverseSurface]. */
    public var inverseOnSurface: Int by signal(inverseOnSurface)
        private set

    /** Semantic error color used for validation failures, badges, and destructive states. */
    public var error: Int by signal(error)
        private set

    /** Content color used for text and icons drawn on top of [error]. */
    public var onError: Int by signal(onError)
        private set

    /** Tonal container color paired with [error] for error banners or highlighted error areas. */
    public var errorContainer: Int by signal(errorContainer)
        private set

    /** Content color used for text and icons drawn on top of [errorContainer]. */
    public var onErrorContainer: Int by signal(onErrorContainer)
        private set

    /** Subtle border color used for outlined buttons, text fields, and segmented buttons. */
    public var outline: Int by signal(outline)
        private set

    /** Lower-emphasis border and divider color used for [HorizontalDivider] and card outlines. */
    public var outlineVariant: Int by signal(outlineVariant)
        private set

    /**
     * Base color used (with reduced alpha) for modal scrims behind dialogs, drawers, and bottom
     * sheets.
     */
    public var scrim: Int by signal(scrim)
        private set

    /** Brightest neutral surface tone in both light and dark themes. */
    public var surfaceBright: Int by signal(surfaceBright)
        private set

    /** Dimmest neutral surface tone in both light and dark themes. */
    public var surfaceDim: Int by signal(surfaceDim)
        private set

    /** Default neutral container surface (mid-level emphasis in the five-step container scale). */
    public var surfaceContainer: Int by signal(surfaceContainer)
        private set

    /** High-emphasis neutral container surface, used for dialogs, menus, and scrolled app bars. */
    public var surfaceContainerHigh: Int by signal(surfaceContainerHigh)
        private set

    /**
     * Highest-emphasis neutral container surface, used for filled cards, switches, and filled text
     * fields.
     */
    public var surfaceContainerHighest: Int by signal(surfaceContainerHighest)
        private set

    /**
     * Low-emphasis neutral container surface, used for elevated cards, modal sheets, and drawers.
     */
    public var surfaceContainerLow: Int by signal(surfaceContainerLow)
        private set

    /**
     * Lowest-emphasis neutral container surface (pure white in light mode, deepest dark in dark
     * mode).
     */
    public var surfaceContainerLowest: Int by signal(surfaceContainerLowest)
        private set

    /** Primary fill tone that stays constant across light and dark themes. */
    public var primaryFixed: Int by signal(primaryFixed)
        private set

    /**
     * Darker, higher-emphasis variant of [primaryFixed] that stays constant across light and dark
     * themes.
     */
    public var primaryFixedDim: Int by signal(primaryFixedDim)
        private set

    /** High-contrast content color drawn on [primaryFixed] and [primaryFixedDim]. */
    public var onPrimaryFixed: Int by signal(onPrimaryFixed)
        private set

    /** Lower-emphasis content color drawn on [primaryFixed] and [primaryFixedDim]. */
    public var onPrimaryFixedVariant: Int by signal(onPrimaryFixedVariant)
        private set

    /** Secondary fill tone that stays constant across light and dark themes. */
    public var secondaryFixed: Int by signal(secondaryFixed)
        private set

    /**
     * Darker, higher-emphasis variant of [secondaryFixed] that stays constant across light and dark
     * themes.
     */
    public var secondaryFixedDim: Int by signal(secondaryFixedDim)
        private set

    /** High-contrast content color drawn on [secondaryFixed] and [secondaryFixedDim]. */
    public var onSecondaryFixed: Int by signal(onSecondaryFixed)
        private set

    /** Lower-emphasis content color drawn on [secondaryFixed] and [secondaryFixedDim]. */
    public var onSecondaryFixedVariant: Int by signal(onSecondaryFixedVariant)
        private set

    /** Tertiary fill tone that stays constant across light and dark themes. */
    public var tertiaryFixed: Int by signal(tertiaryFixed)
        private set

    /**
     * Darker, higher-emphasis variant of [tertiaryFixed] that stays constant across light and dark
     * themes.
     */
    public var tertiaryFixedDim: Int by signal(tertiaryFixedDim)
        private set

    /** High-contrast content color drawn on [tertiaryFixed] and [tertiaryFixedDim]. */
    public var onTertiaryFixed: Int by signal(onTertiaryFixed)
        private set

    /** Lower-emphasis content color drawn on [tertiaryFixed] and [tertiaryFixedDim]. */
    public var onTertiaryFixedVariant: Int by signal(onTertiaryFixedVariant)
        private set

    /**
     * Takes every role from [other] in place (a theme switch): only bindings reading changed roles
     * update, and nothing remounts.
     */
    public fun applyFrom(other: ColorScheme) {
        if (other === this) return
        untrack {
            primary = other.primary
            onPrimary = other.onPrimary
            primaryContainer = other.primaryContainer
            onPrimaryContainer = other.onPrimaryContainer
            inversePrimary = other.inversePrimary
            secondary = other.secondary
            onSecondary = other.onSecondary
            secondaryContainer = other.secondaryContainer
            onSecondaryContainer = other.onSecondaryContainer
            tertiary = other.tertiary
            onTertiary = other.onTertiary
            tertiaryContainer = other.tertiaryContainer
            onTertiaryContainer = other.onTertiaryContainer
            background = other.background
            onBackground = other.onBackground
            surface = other.surface
            onSurface = other.onSurface
            surfaceVariant = other.surfaceVariant
            onSurfaceVariant = other.onSurfaceVariant
            surfaceTint = other.surfaceTint
            inverseSurface = other.inverseSurface
            inverseOnSurface = other.inverseOnSurface
            error = other.error
            onError = other.onError
            errorContainer = other.errorContainer
            onErrorContainer = other.onErrorContainer
            outline = other.outline
            outlineVariant = other.outlineVariant
            scrim = other.scrim
            surfaceBright = other.surfaceBright
            surfaceDim = other.surfaceDim
            surfaceContainer = other.surfaceContainer
            surfaceContainerHigh = other.surfaceContainerHigh
            surfaceContainerHighest = other.surfaceContainerHighest
            surfaceContainerLow = other.surfaceContainerLow
            surfaceContainerLowest = other.surfaceContainerLowest
            primaryFixed = other.primaryFixed
            primaryFixedDim = other.primaryFixedDim
            onPrimaryFixed = other.onPrimaryFixed
            onPrimaryFixedVariant = other.onPrimaryFixedVariant
            secondaryFixed = other.secondaryFixed
            secondaryFixedDim = other.secondaryFixedDim
            onSecondaryFixed = other.onSecondaryFixed
            onSecondaryFixedVariant = other.onSecondaryFixedVariant
            tertiaryFixed = other.tertiaryFixed
            tertiaryFixedDim = other.tertiaryFixedDim
            onTertiaryFixed = other.onTertiaryFixed
            onTertiaryFixedVariant = other.onTertiaryFixedVariant
        }
    }

    /** Creates an independent copy with the same current role values (untracked). */
    internal fun copy(): ColorScheme = untrack {
        ColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            inversePrimary = inversePrimary,
            secondary = secondary,
            onSecondary = onSecondary,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = onSecondaryContainer,
            tertiary = tertiary,
            onTertiary = onTertiary,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = onTertiaryContainer,
            background = background,
            onBackground = onBackground,
            surface = surface,
            onSurface = onSurface,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant,
            surfaceTint = surfaceTint,
            inverseSurface = inverseSurface,
            inverseOnSurface = inverseOnSurface,
            error = error,
            onError = onError,
            errorContainer = errorContainer,
            onErrorContainer = onErrorContainer,
            outline = outline,
            outlineVariant = outlineVariant,
            scrim = scrim,
            surfaceBright = surfaceBright,
            surfaceDim = surfaceDim,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceContainerHigh,
            surfaceContainerHighest = surfaceContainerHighest,
            surfaceContainerLow = surfaceContainerLow,
            surfaceContainerLowest = surfaceContainerLowest,
            primaryFixed = primaryFixed,
            primaryFixedDim = primaryFixedDim,
            onPrimaryFixed = onPrimaryFixed,
            onPrimaryFixedVariant = onPrimaryFixedVariant,
            secondaryFixed = secondaryFixed,
            secondaryFixedDim = secondaryFixedDim,
            onSecondaryFixed = onSecondaryFixed,
            onSecondaryFixedVariant = onSecondaryFixedVariant,
            tertiaryFixed = tertiaryFixed,
            tertiaryFixedDim = tertiaryFixedDim,
            onTertiaryFixed = onTertiaryFixed,
            onTertiaryFixedVariant = onTertiaryFixedVariant,
        )
    }
}

private fun c(argb: Long): Int = argb.toInt()

/** Material 3's baseline light scheme; pass named arguments to override individual roles. */
public fun lightColorScheme(
    primary: Int = c(0xFF6750A4),
    onPrimary: Int = c(0xFFFFFFFF),
    primaryContainer: Int = c(0xFFEADDFF),
    onPrimaryContainer: Int = c(0xFF21005D),
    inversePrimary: Int = c(0xFFD0BCFF),
    secondary: Int = c(0xFF625B71),
    onSecondary: Int = c(0xFFFFFFFF),
    secondaryContainer: Int = c(0xFFE8DEF8),
    onSecondaryContainer: Int = c(0xFF1D192B),
    tertiary: Int = c(0xFF7D5260),
    onTertiary: Int = c(0xFFFFFFFF),
    tertiaryContainer: Int = c(0xFFFFD8E4),
    onTertiaryContainer: Int = c(0xFF31111D),
    background: Int = c(0xFFFEF7FF),
    onBackground: Int = c(0xFF1D1B20),
    surface: Int = c(0xFFFEF7FF),
    onSurface: Int = c(0xFF1D1B20),
    surfaceVariant: Int = c(0xFFE7E0EC),
    onSurfaceVariant: Int = c(0xFF49454F),
    surfaceTint: Int = primary,
    inverseSurface: Int = c(0xFF322F35),
    inverseOnSurface: Int = c(0xFFF5EFF7),
    error: Int = c(0xFFB3261E),
    onError: Int = c(0xFFFFFFFF),
    errorContainer: Int = c(0xFFF9DEDC),
    onErrorContainer: Int = c(0xFF410E0B),
    outline: Int = c(0xFF79747E),
    outlineVariant: Int = c(0xFFCAC4D0),
    scrim: Int = c(0xFF000000),
    surfaceBright: Int = c(0xFFFEF7FF),
    surfaceDim: Int = c(0xFFDED8E1),
    surfaceContainer: Int = c(0xFFF3EDF7),
    surfaceContainerHigh: Int = c(0xFFECE6F0),
    surfaceContainerHighest: Int = c(0xFFE6E0E9),
    surfaceContainerLow: Int = c(0xFFF7F2FA),
    surfaceContainerLowest: Int = c(0xFFFFFFFF),
    primaryFixed: Int = c(0xFFEADDFF),
    primaryFixedDim: Int = c(0xFFD0BCFF),
    onPrimaryFixed: Int = c(0xFF21005D),
    onPrimaryFixedVariant: Int = c(0xFF4F378B),
    secondaryFixed: Int = c(0xFFE8DEF8),
    secondaryFixedDim: Int = c(0xFFCCC2DC),
    onSecondaryFixed: Int = c(0xFF1D192B),
    onSecondaryFixedVariant: Int = c(0xFF4A4458),
    tertiaryFixed: Int = c(0xFFFFD8E4),
    tertiaryFixedDim: Int = c(0xFFEFB8C8),
    onTertiaryFixed: Int = c(0xFF31111D),
    onTertiaryFixedVariant: Int = c(0xFF633B48),
): ColorScheme =
    ColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = inversePrimary,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = background,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = surfaceTint,
        inverseSurface = inverseSurface,
        inverseOnSurface = inverseOnSurface,
        error = error,
        onError = onError,
        errorContainer = errorContainer,
        onErrorContainer = onErrorContainer,
        outline = outline,
        outlineVariant = outlineVariant,
        scrim = scrim,
        surfaceBright = surfaceBright,
        surfaceDim = surfaceDim,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        surfaceContainerHighest = surfaceContainerHighest,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainerLowest = surfaceContainerLowest,
        primaryFixed = primaryFixed,
        primaryFixedDim = primaryFixedDim,
        onPrimaryFixed = onPrimaryFixed,
        onPrimaryFixedVariant = onPrimaryFixedVariant,
        secondaryFixed = secondaryFixed,
        secondaryFixedDim = secondaryFixedDim,
        onSecondaryFixed = onSecondaryFixed,
        onSecondaryFixedVariant = onSecondaryFixedVariant,
        tertiaryFixed = tertiaryFixed,
        tertiaryFixedDim = tertiaryFixedDim,
        onTertiaryFixed = onTertiaryFixed,
        onTertiaryFixedVariant = onTertiaryFixedVariant,
    )

/** Material 3's baseline dark scheme; pass named arguments to override individual roles. */
public fun darkColorScheme(
    primary: Int = c(0xFFD0BCFF),
    onPrimary: Int = c(0xFF381E72),
    primaryContainer: Int = c(0xFF4F378B),
    onPrimaryContainer: Int = c(0xFFEADDFF),
    inversePrimary: Int = c(0xFF6750A4),
    secondary: Int = c(0xFFCCC2DC),
    onSecondary: Int = c(0xFF332D41),
    secondaryContainer: Int = c(0xFF4A4458),
    onSecondaryContainer: Int = c(0xFFE8DEF8),
    tertiary: Int = c(0xFFEFB8C8),
    onTertiary: Int = c(0xFF492532),
    tertiaryContainer: Int = c(0xFF633B48),
    onTertiaryContainer: Int = c(0xFFFFD8E4),
    background: Int = c(0xFF141218),
    onBackground: Int = c(0xFFE6E0E9),
    surface: Int = c(0xFF141218),
    onSurface: Int = c(0xFFE6E0E9),
    surfaceVariant: Int = c(0xFF49454F),
    onSurfaceVariant: Int = c(0xFFCAC4D0),
    surfaceTint: Int = primary,
    inverseSurface: Int = c(0xFFE6E0E9),
    inverseOnSurface: Int = c(0xFF322F35),
    error: Int = c(0xFFF2B8B5),
    onError: Int = c(0xFF601410),
    errorContainer: Int = c(0xFF8C1D18),
    onErrorContainer: Int = c(0xFFF9DEDC),
    outline: Int = c(0xFF938F99),
    outlineVariant: Int = c(0xFF49454F),
    scrim: Int = c(0xFF000000),
    surfaceBright: Int = c(0xFF3B383E),
    surfaceDim: Int = c(0xFF141218),
    surfaceContainer: Int = c(0xFF211F26),
    surfaceContainerHigh: Int = c(0xFF2B2930),
    surfaceContainerHighest: Int = c(0xFF36343B),
    surfaceContainerLow: Int = c(0xFF1D1B20),
    surfaceContainerLowest: Int = c(0xFF0F0D13),
    primaryFixed: Int = c(0xFFEADDFF),
    primaryFixedDim: Int = c(0xFFD0BCFF),
    onPrimaryFixed: Int = c(0xFF21005D),
    onPrimaryFixedVariant: Int = c(0xFF4F378B),
    secondaryFixed: Int = c(0xFFE8DEF8),
    secondaryFixedDim: Int = c(0xFFCCC2DC),
    onSecondaryFixed: Int = c(0xFF1D192B),
    onSecondaryFixedVariant: Int = c(0xFF4A4458),
    tertiaryFixed: Int = c(0xFFFFD8E4),
    tertiaryFixedDim: Int = c(0xFFEFB8C8),
    onTertiaryFixed: Int = c(0xFF31111D),
    onTertiaryFixedVariant: Int = c(0xFF633B48),
): ColorScheme =
    ColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = inversePrimary,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = background,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = surfaceTint,
        inverseSurface = inverseSurface,
        inverseOnSurface = inverseOnSurface,
        error = error,
        onError = onError,
        errorContainer = errorContainer,
        onErrorContainer = onErrorContainer,
        outline = outline,
        outlineVariant = outlineVariant,
        scrim = scrim,
        surfaceBright = surfaceBright,
        surfaceDim = surfaceDim,
        surfaceContainer = surfaceContainer,
        surfaceContainerHigh = surfaceContainerHigh,
        surfaceContainerHighest = surfaceContainerHighest,
        surfaceContainerLow = surfaceContainerLow,
        surfaceContainerLowest = surfaceContainerLowest,
        primaryFixed = primaryFixed,
        primaryFixedDim = primaryFixedDim,
        onPrimaryFixed = onPrimaryFixed,
        onPrimaryFixedVariant = onPrimaryFixedVariant,
        secondaryFixed = secondaryFixed,
        secondaryFixedDim = secondaryFixedDim,
        onSecondaryFixed = onSecondaryFixed,
        onSecondaryFixedVariant = onSecondaryFixedVariant,
        tertiaryFixed = tertiaryFixed,
        tertiaryFixedDim = tertiaryFixedDim,
        onTertiaryFixed = onTertiaryFixed,
        onTertiaryFixedVariant = onTertiaryFixedVariant,
    )

/**
 * Keeps one [ColorScheme] that follows the system's dark-mode setting ([systemDarkTheme]) live:
 * starts with [dark] or [light] and calls [ColorScheme.applyFrom] whenever the system switches, so
 * bindings reading changed roles recolor in place without remounting.
 *
 * ```kotlin
 * val scheme = rememberSystemColorScheme(
 *     light = { dynamicLightColorScheme(context) },
 *     dark = { dynamicDarkColorScheme(context) },
 * )
 * MaterialTheme(colorScheme = scheme) { … }
 * ```
 */
@Ui
public fun rememberSystemColorScheme(
    @Once light: () -> ColorScheme = ::lightColorScheme,
    @Once dark: () -> ColorScheme = ::darkColorScheme,
): ColorScheme {
    val isDark = systemDarkTheme()
    val scheme = if (isDark.peek()) dark() else light()
    renderEffect({ isDark.value }) { d, prev ->
        if (prev != null) scheme.applyFrom(if (d) dark() else light())
    }
    return scheme
}

/**
 * Convenience overload of [rememberSystemColorScheme] for pre-built [light] and [dark] schemes.
 * Copies the initial scheme so switching never mutates [light] or [dark].
 */
@Ui
public fun rememberSystemColorScheme(
    @Once light: ColorScheme,
    @Once dark: ColorScheme,
): ColorScheme {
    val isDark = systemDarkTheme()
    val scheme = (if (isDark.peek()) dark else light).copy()
    renderEffect({ isDark.value }) { d, prev ->
        if (prev != null) scheme.applyFrom(if (d) dark else light)
    }
    return scheme
}

/** A role of the Material 3 type scale. Text has its line height even on a single line. */
private fun m3Style(
    size: Float,
    lineHeight: Float,
    tracking: Float = 0f,
    weight: FontWeight = FontWeight.Normal,
): TextStyle =
    TextStyle(
        fontSizeSp = size,
        fontWeight = weight,
        lineHeightSp = lineHeight,
        letterSpacingSp = if (tracking == 0f) Float.NaN else tracking,
    )

/**
 * Material 3's full 15-role type scale (display, headline, title, body, label × large, medium,
 * small), with Material 3's sizes, line heights, letter spacing (in sp) and weights.
 *
 * Every role is backed by a reactive signal, so switching typography in place via [applyFrom]
 * updates only the text bindings that read a changed role without remounting.
 */
public class Typography(
    displayLarge: TextStyle = m3Style(57f, 64f, tracking = -0.25f),
    displayMedium: TextStyle = m3Style(45f, 52f),
    displaySmall: TextStyle = m3Style(36f, 44f),
    headlineLarge: TextStyle = m3Style(32f, 40f),
    headlineMedium: TextStyle = m3Style(28f, 36f),
    headlineSmall: TextStyle = m3Style(24f, 32f),
    titleLarge: TextStyle = m3Style(22f, 28f),
    titleMedium: TextStyle = m3Style(16f, 24f, tracking = 0.15f, weight = FontWeight.Medium),
    titleSmall: TextStyle = m3Style(14f, 20f, tracking = 0.1f, weight = FontWeight.Medium),
    bodyLarge: TextStyle = m3Style(16f, 24f, tracking = 0.5f),
    bodyMedium: TextStyle = m3Style(14f, 20f, tracking = 0.25f),
    bodySmall: TextStyle = m3Style(12f, 16f, tracking = 0.4f),
    labelLarge: TextStyle = m3Style(14f, 20f, tracking = 0.1f, weight = FontWeight.Medium),
    labelMedium: TextStyle = m3Style(12f, 16f, tracking = 0.5f, weight = FontWeight.Medium),
    labelSmall: TextStyle = m3Style(11f, 16f, tracking = 0.5f, weight = FontWeight.Medium),
) {
    /** Largest display style (57 sp, Normal), reserved for short hero text or numerals. */
    public var displayLarge: TextStyle by signal(displayLarge)
        private set

    /** Medium display style (45 sp, Normal) for prominent display headings. */
    public var displayMedium: TextStyle by signal(displayMedium)
        private set

    /** Small display style (36 sp, Normal) for compact hero titles. */
    public var displaySmall: TextStyle by signal(displaySmall)
        private set

    /** Large headline style (32 sp, Normal) for primary screen headers. */
    public var headlineLarge: TextStyle by signal(headlineLarge)
        private set

    /** Medium headline style (28 sp, Normal) for secondary headers and large app bar titles. */
    public var headlineMedium: TextStyle by signal(headlineMedium)
        private set

    /** Small headline style (24 sp, Normal) for dialog titles and medium app bar titles. */
    public var headlineSmall: TextStyle by signal(headlineSmall)
        private set

    /** Large title style (22 sp, Normal) for top app bar titles and section headers. */
    public var titleLarge: TextStyle by signal(titleLarge)
        private set

    /** Medium title style (16 sp, Medium) for card titles and emphasized list headers. */
    public var titleMedium: TextStyle by signal(titleMedium)
        private set

    /** Small title style (14 sp, Medium) for tab labels, tooltip titles, and subheadings. */
    public var titleSmall: TextStyle by signal(titleSmall)
        private set

    /** Default body style (16 sp, Normal) for primary prose and list item headlines. */
    public var bodyLarge: TextStyle by signal(bodyLarge)
        private set

    /** Secondary body style (14 sp, Normal) for supporting copy, dialogs, and snackbars. */
    public var bodyMedium: TextStyle by signal(bodyMedium)
        private set

    /** Compact body style (12 sp, Normal) for captions, plain tooltips, and helper text. */
    public var bodySmall: TextStyle by signal(bodySmall)
        private set

    /** Large label style (14 sp, Medium) for buttons, chips, and segmented controls. */
    public var labelLarge: TextStyle by signal(labelLarge)
        private set

    /** Medium label style (12 sp, Medium) for navigation bar/rail labels and overlines. */
    public var labelMedium: TextStyle by signal(labelMedium)
        private set

    /** Small label style (11 sp, Medium) for badges and dense metadata. */
    public var labelSmall: TextStyle by signal(labelSmall)
        private set

    /**
     * Takes every role from [other] in place: only bindings reading changed roles update, and
     * nothing remounts.
     */
    public fun applyFrom(other: Typography) {
        if (other === this) return
        untrack {
            displayLarge = other.displayLarge
            displayMedium = other.displayMedium
            displaySmall = other.displaySmall
            headlineLarge = other.headlineLarge
            headlineMedium = other.headlineMedium
            headlineSmall = other.headlineSmall
            titleLarge = other.titleLarge
            titleMedium = other.titleMedium
            titleSmall = other.titleSmall
            bodyLarge = other.bodyLarge
            bodyMedium = other.bodyMedium
            bodySmall = other.bodySmall
            labelLarge = other.labelLarge
            labelMedium = other.labelMedium
            labelSmall = other.labelSmall
        }
    }

    /** Creates an independent copy with the same current role values (untracked). */
    internal fun copy(): Typography = untrack {
        Typography(
            displayLarge = displayLarge,
            displayMedium = displayMedium,
            displaySmall = displaySmall,
            headlineLarge = headlineLarge,
            headlineMedium = headlineMedium,
            headlineSmall = headlineSmall,
            titleLarge = titleLarge,
            titleMedium = titleMedium,
            titleSmall = titleSmall,
            bodyLarge = bodyLarge,
            bodyMedium = bodyMedium,
            bodySmall = bodySmall,
            labelLarge = labelLarge,
            labelMedium = labelMedium,
            labelSmall = labelSmall,
        )
    }
}

/**
 * Material 3's six-step corner shape scale.
 *
 * Passed as `@Once` to [MaterialTheme] and read via [MaterialTheme.shapes].
 *
 * @param extraSmall 4 dp rounded corners (menus, snackbars, plain tooltips, filled text fields).
 * @param small 8 dp rounded corners (chips, small FABs, rich tooltips).
 * @param medium 12 dp rounded corners (cards, standard FABs).
 * @param large 16 dp rounded corners (drawers, large FABs).
 * @param extraLarge 28 dp rounded corners (dialogs, modal bottom sheets).
 * @param full Pill / circular shape (`1000.dp` radius, clamped to half the shortest edge).
 */
public class Shapes(
    public val extraSmall: Shape = RoundedCornerShape(4.dp),
    public val small: Shape = RoundedCornerShape(8.dp),
    public val medium: Shape = RoundedCornerShape(12.dp),
    public val large: Shape = RoundedCornerShape(16.dp),
    public val extraLarge: Shape = RoundedCornerShape(28.dp),
    public val full: Shape = RoundedCornerShape(1000.dp),
)

private val LocalColorScheme = contextOf<ColorScheme?>(null)
private val LocalTypography = contextOf<Typography?>(null)
private val LocalShapes = contextOf(Shapes())

/**
 * Accessor for the active Material 3 theme provided by an enclosing [MaterialTheme] call.
 *
 * Read color and typography roles inside tracked scopes (such as style lambdas like `background {
 * MaterialTheme.colorScheme.primary }`, `derived`, or component bindings) so in-place theme
 * switches update only the affected bindings without remounting.
 */
public object MaterialTheme {
    /** The active [ColorScheme], or the baseline light scheme when read outside [MaterialTheme]. */
    public val colorScheme: ColorScheme
        get() = LocalColorScheme.current ?: DefaultLight

    /**
     * The active [Typography], or the baseline Material 3 type scale when read outside
     * [MaterialTheme].
     */
    public val typography: Typography
        get() = LocalTypography.current ?: DefaultTypography

    /** The active [Shapes] scale, or the default [Shapes] when read outside [MaterialTheme]. */
    public val shapes: Shapes
        get() = LocalShapes.current

    /** The active [MotionScheme] provided through [LocalMotionScheme]. */
    public val motionScheme: MotionScheme
        get() = LocalMotionScheme.current

    private val DefaultLight by lazy { lightColorScheme() }
    private val DefaultTypography by lazy { Typography() }
}

/**
 * Provides a Material 3 theme to [content] via Crow context locals:
 * - [MaterialTheme.colorScheme] and [MaterialTheme.typography] (live; switchable without
 *   remounting)
 * - [MaterialTheme.shapes] and [LocalMotionScheme] (`@Once`, defaulting to [MotionScheme.Bouncy])
 * - [LocalIndication] set to a bounded Material 3 [ripple]
 * - [LocalContentColor] bound reactively to `colorScheme.onSurface`
 * - [crow.ui.LocalTextSelectionColors] bound reactively to `colorScheme.primary` (40% alpha
 *   highlight)
 * - [LocalTextStyle] seeded with the initial `typography.bodyLarge`
 *
 * [colorScheme] and [typography] may each be either a single instance mutated in place with
 * `applyFrom` (such as one from [rememberSystemColorScheme]) or a reactive expression
 * (`MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme)`), which keeps one backing
 * instance and updates it in place via `applyFrom` without remounting [content].
 *
 * @param colorScheme Active color roles (live). Defaults to [lightColorScheme].
 * @param typography Active type scale (live). Defaults to baseline [Typography]. Note that the root
 *   [LocalTextStyle] is seeded once from the initial `typography.bodyLarge`.
 * @param shapes Shape scale (`@Once`). Defaults to [Shapes].
 * @param motionScheme Motion preset for style and component springs (`@Once`). Defaults to
 *   [MotionScheme.Bouncy].
 * @param content The themed UI subtree.
 */
@Ui
public fun MaterialTheme(
    colorScheme: ColorScheme = lightColorScheme(),
    typography: Typography = Typography(),
    @Once shapes: Shapes = Shapes(),
    @Once motionScheme: MotionScheme = MotionScheme.Bouncy,
    content: @Ui () -> Unit,
) {
    val live = liveProp(colorScheme)
    val scheme =
        if (live != null) {
            val backing = untrack { live.get() }.copy()
            renderEffect({ live.get() }) { next, prev ->
                if (prev != null) backing.applyFrom(next)
            }
            backing
        } else {
            untrack { colorScheme }
        }
    val liveType = liveProp(typography)
    val type =
        if (liveType != null) {
            val backing = untrack { liveType.get() }.copy()
            renderEffect({ liveType.get() }) { next, prev ->
                if (prev != null) backing.applyFrom(next)
            }
            backing
        } else {
            untrack { typography }
        }
    val onSurface: Read<Int> = derived { scheme.onSurface }
    // Material's text selection: the primary color, its highlight at 40% (Compose's default).
    val selection: Read<crow.ui.TextSelectionColors> = derived {
        crow.ui.TextSelectionColors(scheme.primary, scheme.primary.withAlpha(0.4f))
    }
    LocalColorScheme(scheme) {
        LocalTypography(type) {
            LocalShapes(shapes) {
                LocalMotionScheme(motionScheme) {
                    crow.runtime.LocalNavTransition(crow.ui.MaterialPredictiveTransition()) {
                        LocalIndication(DefaultRipple) {
                            LocalContentColor(onSurface) {
                                crow.ui.LocalTextSelectionColors(selection) {
                                    LocalTextStyle(untrack { type.bodyLarge }) { content() }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Material 3 navigation transition aliases built on `crow-ui`'s neutral transition primitives
 * (NAVIGATION-MOTION.md Decisions #1 & §5).
 */
public object MaterialTransitions {
    /**
     * Authentic Material 3 predictive back with edge-aware shift, thumb-Y tracking, and bezel
     * corner morph.
     */
    public fun predictiveBack(): crow.ui.SpatialNavTransition =
        crow.ui.MaterialPredictiveTransition()

    /** Material shared-axis transition along [axis]. */
    public fun sharedAxis(
        axis: crow.ui.SharedAxis = crow.ui.SharedAxis.X
    ): crow.ui.SharedAxisTransition = crow.ui.SharedAxisTransition(axis)

    /** Material fade-through transition for peer destinations. */
    public fun fadeThrough(): crow.ui.FadeThroughTransition = crow.ui.FadeThroughTransition()

    /** Multi-depth stacked cards transition. */
    public fun stackedCards(visibleDepth: Int = 3): crow.ui.SpatialNavTransition =
        crow.ui.StackedCardsTransition(visibleDepth = visibleDepth)
}
