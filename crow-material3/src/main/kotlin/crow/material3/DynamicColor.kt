package crow.material3

import android.annotation.TargetApi
import android.content.Context
import android.os.Build

/**
 * Builds a light [ColorScheme] derived from the user's wallpaper on Android 12+ (API 31+), matching
 * Jetpack Compose Material 3's dynamic color mapping:
 * - On Android 14+ (API 34+), reads the system's semantic `android.R.color.system_*` tokens so
 *   contrast levels and Monet theme styles are respected automatically (error and scrim roles keep
 *   baseline light values).
 * - On Android 12–13 (API 31–33), maps the system's `system_accent*` and `system_neutral2_*` tonal
 *   palettes, interpolating intermediate surface tones between adjacent stops (error roles keep
 *   baseline light values).
 * - Below API 31, falls back to the baseline [lightColorScheme].
 *
 * @param context Android context used to resolve system color resources.
 */
public fun dynamicLightColorScheme(context: Context): ColorScheme =
    when {
        Build.VERSION.SDK_INT >= 34 -> dynamicLightColorScheme34 { context.getColor(it) }
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme31 { context.getColor(it) }
        else -> lightColorScheme()
    }

/**
 * Builds a dark [ColorScheme] derived from the user's wallpaper on Android 12+ (API 31+), using the
 * same API 34+ semantic tokens and API 31–33 tonal palette mapping as [dynamicLightColorScheme].
 * Falls back to the baseline [darkColorScheme] below API 31.
 *
 * @param context Android context used to resolve system color resources.
 */
public fun dynamicDarkColorScheme(context: Context): ColorScheme =
    when {
        Build.VERSION.SDK_INT >= 34 -> dynamicDarkColorScheme34 { context.getColor(it) }
        Build.VERSION.SDK_INT >= 31 -> dynamicDarkColorScheme31 { context.getColor(it) }
        else -> darkColorScheme()
    }

/**
 * Maps Android 12–13's `system_accent*` and `system_neutral2_*` tonal palette resources to a light
 * [ColorScheme], matching Compose Material 3's `dynamicLightColorScheme31`. Error roles keep the
 * baseline light values.
 *
 * The neutral roles (surfaces, background, onSurface) deliberately come from `system_neutral2_*`
 * (neutral variant), not `system_neutral1_*`: on API 31–33 the neutral palette has chroma 4 and
 * reads as flat gray, so AndroidX uses neutral variant's chroma 8 instead (see the comment in
 * AndroidX's `DynamicTonalPalette.android.kt`, Material 3 1.5.0). Keep this parity; audit R-02 was
 * a false positive.
 */
@TargetApi(31)
internal fun dynamicLightColorScheme31(colorOf: (Int) -> Int): ColorScheme {
    val primary40 = colorOf(android.R.color.system_accent1_600)
    val nv100 = colorOf(android.R.color.system_neutral2_0)
    val nv99 = colorOf(android.R.color.system_neutral2_10)
    val nv95 = colorOf(android.R.color.system_neutral2_50)
    val nv90 = colorOf(android.R.color.system_neutral2_100)
    val nv80 = colorOf(android.R.color.system_neutral2_200)
    val nv50 = colorOf(android.R.color.system_neutral2_500)
    val nv30 = colorOf(android.R.color.system_neutral2_700)
    val nv20 = colorOf(android.R.color.system_neutral2_800)
    val nv10 = colorOf(android.R.color.system_neutral2_900)
    val nv0 = colorOf(android.R.color.system_neutral2_1000)

    val nv98 = lerpOpaqueColor(nv99, nv95, 0.25f)
    val nv96 = lerpOpaqueColor(nv99, nv95, 0.75f)
    val nv94 = lerpOpaqueColor(nv95, nv90, 0.20f)
    val nv92 = lerpOpaqueColor(nv95, nv90, 0.60f)
    val nv87 = lerpOpaqueColor(nv90, nv80, 0.30f)

    return lightColorScheme(
        primary = primary40,
        onPrimary = colorOf(android.R.color.system_accent1_0),
        primaryContainer = colorOf(android.R.color.system_accent1_100),
        onPrimaryContainer = colorOf(android.R.color.system_accent1_900),
        inversePrimary = colorOf(android.R.color.system_accent1_200),
        secondary = colorOf(android.R.color.system_accent2_600),
        onSecondary = colorOf(android.R.color.system_accent2_0),
        secondaryContainer = colorOf(android.R.color.system_accent2_100),
        onSecondaryContainer = colorOf(android.R.color.system_accent2_900),
        tertiary = colorOf(android.R.color.system_accent3_600),
        onTertiary = colorOf(android.R.color.system_accent3_0),
        tertiaryContainer = colorOf(android.R.color.system_accent3_100),
        onTertiaryContainer = colorOf(android.R.color.system_accent3_900),
        background = nv98,
        onBackground = nv10,
        surface = nv98,
        onSurface = nv10,
        surfaceVariant = nv90,
        onSurfaceVariant = nv30,
        surfaceTint = primary40,
        inverseSurface = nv20,
        inverseOnSurface = nv95,
        outline = nv50,
        outlineVariant = nv80,
        scrim = nv0,
        surfaceBright = nv98,
        surfaceDim = nv87,
        surfaceContainerLowest = nv100,
        surfaceContainerLow = nv96,
        surfaceContainer = nv94,
        surfaceContainerHigh = nv92,
        surfaceContainerHighest = nv90,
        primaryFixed = colorOf(android.R.color.system_accent1_100),
        primaryFixedDim = colorOf(android.R.color.system_accent1_200),
        onPrimaryFixed = colorOf(android.R.color.system_accent1_900),
        onPrimaryFixedVariant = colorOf(android.R.color.system_accent1_700),
        secondaryFixed = colorOf(android.R.color.system_accent2_100),
        secondaryFixedDim = colorOf(android.R.color.system_accent2_200),
        onSecondaryFixed = colorOf(android.R.color.system_accent2_900),
        onSecondaryFixedVariant = colorOf(android.R.color.system_accent2_700),
        tertiaryFixed = colorOf(android.R.color.system_accent3_100),
        tertiaryFixedDim = colorOf(android.R.color.system_accent3_200),
        onTertiaryFixed = colorOf(android.R.color.system_accent3_900),
        onTertiaryFixedVariant = colorOf(android.R.color.system_accent3_700),
    )
}

/**
 * Maps Android 12–13's `system_accent*` and `system_neutral2_*` tonal palette resources to a dark
 * [ColorScheme], matching Compose Material 3's `dynamicDarkColorScheme31`. Error roles keep the
 * baseline dark values.
 */
@TargetApi(31)
internal fun dynamicDarkColorScheme31(colorOf: (Int) -> Int): ColorScheme {
    val primary80 = colorOf(android.R.color.system_accent1_200)
    val nv90 = colorOf(android.R.color.system_neutral2_100)
    val nv80 = colorOf(android.R.color.system_neutral2_200)
    val nv60 = colorOf(android.R.color.system_neutral2_400)
    val nv30 = colorOf(android.R.color.system_neutral2_700)
    val nv20 = colorOf(android.R.color.system_neutral2_800)
    val nv10 = colorOf(android.R.color.system_neutral2_900)
    val nv0 = colorOf(android.R.color.system_neutral2_1000)

    val nv24 = lerpOpaqueColor(nv30, nv20, 0.60f)
    val nv22 = lerpOpaqueColor(nv30, nv20, 0.80f)
    val nv17 = lerpOpaqueColor(nv20, nv10, 0.30f)
    val nv12 = lerpOpaqueColor(nv20, nv10, 0.80f)
    val nv6 = lerpOpaqueColor(nv10, nv0, 0.40f)
    val nv4 = lerpOpaqueColor(nv10, nv0, 0.60f)

    return darkColorScheme(
        primary = primary80,
        onPrimary = colorOf(android.R.color.system_accent1_800),
        primaryContainer = colorOf(android.R.color.system_accent1_700),
        onPrimaryContainer = colorOf(android.R.color.system_accent1_100),
        inversePrimary = colorOf(android.R.color.system_accent1_600),
        secondary = colorOf(android.R.color.system_accent2_200),
        onSecondary = colorOf(android.R.color.system_accent2_800),
        secondaryContainer = colorOf(android.R.color.system_accent2_700),
        onSecondaryContainer = colorOf(android.R.color.system_accent2_100),
        tertiary = colorOf(android.R.color.system_accent3_200),
        onTertiary = colorOf(android.R.color.system_accent3_800),
        tertiaryContainer = colorOf(android.R.color.system_accent3_700),
        onTertiaryContainer = colorOf(android.R.color.system_accent3_100),
        background = nv6,
        onBackground = nv90,
        surface = nv6,
        onSurface = nv90,
        surfaceVariant = nv30,
        onSurfaceVariant = nv80,
        surfaceTint = primary80,
        inverseSurface = nv90,
        inverseOnSurface = nv20,
        outline = nv60,
        outlineVariant = nv30,
        scrim = nv0,
        surfaceBright = nv24,
        surfaceDim = nv6,
        surfaceContainerLowest = nv4,
        surfaceContainerLow = nv10,
        surfaceContainer = nv12,
        surfaceContainerHigh = nv17,
        surfaceContainerHighest = nv22,
        primaryFixed = colorOf(android.R.color.system_accent1_100),
        primaryFixedDim = colorOf(android.R.color.system_accent1_200),
        onPrimaryFixed = colorOf(android.R.color.system_accent1_900),
        onPrimaryFixedVariant = colorOf(android.R.color.system_accent1_700),
        secondaryFixed = colorOf(android.R.color.system_accent2_100),
        secondaryFixedDim = colorOf(android.R.color.system_accent2_200),
        onSecondaryFixed = colorOf(android.R.color.system_accent2_900),
        onSecondaryFixedVariant = colorOf(android.R.color.system_accent2_700),
        tertiaryFixed = colorOf(android.R.color.system_accent3_100),
        tertiaryFixedDim = colorOf(android.R.color.system_accent3_200),
        onTertiaryFixed = colorOf(android.R.color.system_accent3_900),
        onTertiaryFixedVariant = colorOf(android.R.color.system_accent3_700),
    )
}

/**
 * Maps Android 14+'s semantic `android.R.color.system_*` resources to a light [ColorScheme],
 * matching Compose Material 3's `dynamicLightColorScheme34`. Error and scrim roles keep the
 * baseline light values.
 */
@TargetApi(34)
internal fun dynamicLightColorScheme34(colorOf: (Int) -> Int): ColorScheme {
    val primary = colorOf(android.R.color.system_primary_light)
    return lightColorScheme(
        primary = primary,
        onPrimary = colorOf(android.R.color.system_on_primary_light),
        primaryContainer = colorOf(android.R.color.system_primary_container_light),
        onPrimaryContainer = colorOf(android.R.color.system_on_primary_container_light),
        inversePrimary = colorOf(android.R.color.system_primary_dark),
        secondary = colorOf(android.R.color.system_secondary_light),
        onSecondary = colorOf(android.R.color.system_on_secondary_light),
        secondaryContainer = colorOf(android.R.color.system_secondary_container_light),
        onSecondaryContainer = colorOf(android.R.color.system_on_secondary_container_light),
        tertiary = colorOf(android.R.color.system_tertiary_light),
        onTertiary = colorOf(android.R.color.system_on_tertiary_light),
        tertiaryContainer = colorOf(android.R.color.system_tertiary_container_light),
        onTertiaryContainer = colorOf(android.R.color.system_on_tertiary_container_light),
        background = colorOf(android.R.color.system_background_light),
        onBackground = colorOf(android.R.color.system_on_background_light),
        surface = colorOf(android.R.color.system_surface_light),
        onSurface = colorOf(android.R.color.system_on_surface_light),
        surfaceVariant = colorOf(android.R.color.system_surface_variant_light),
        onSurfaceVariant = colorOf(android.R.color.system_on_surface_variant_light),
        surfaceTint = primary,
        inverseSurface = colorOf(android.R.color.system_surface_dark),
        inverseOnSurface = colorOf(android.R.color.system_on_surface_dark),
        outline = colorOf(android.R.color.system_outline_light),
        outlineVariant = colorOf(android.R.color.system_outline_variant_light),
        surfaceBright = colorOf(android.R.color.system_surface_bright_light),
        surfaceDim = colorOf(android.R.color.system_surface_dim_light),
        surfaceContainerLowest = colorOf(android.R.color.system_surface_container_lowest_light),
        surfaceContainerLow = colorOf(android.R.color.system_surface_container_low_light),
        surfaceContainer = colorOf(android.R.color.system_surface_container_light),
        surfaceContainerHigh = colorOf(android.R.color.system_surface_container_high_light),
        surfaceContainerHighest = colorOf(android.R.color.system_surface_container_highest_light),
        primaryFixed = colorOf(android.R.color.system_primary_fixed),
        primaryFixedDim = colorOf(android.R.color.system_primary_fixed_dim),
        onPrimaryFixed = colorOf(android.R.color.system_on_primary_fixed),
        onPrimaryFixedVariant = colorOf(android.R.color.system_on_primary_fixed_variant),
        secondaryFixed = colorOf(android.R.color.system_secondary_fixed),
        secondaryFixedDim = colorOf(android.R.color.system_secondary_fixed_dim),
        onSecondaryFixed = colorOf(android.R.color.system_on_secondary_fixed),
        onSecondaryFixedVariant = colorOf(android.R.color.system_on_secondary_fixed_variant),
        tertiaryFixed = colorOf(android.R.color.system_tertiary_fixed),
        tertiaryFixedDim = colorOf(android.R.color.system_tertiary_fixed_dim),
        onTertiaryFixed = colorOf(android.R.color.system_on_tertiary_fixed),
        onTertiaryFixedVariant = colorOf(android.R.color.system_on_tertiary_fixed_variant),
    )
}

/**
 * Maps Android 14+'s semantic `android.R.color.system_*` resources to a dark [ColorScheme],
 * matching Compose Material 3's `dynamicDarkColorScheme34`. Error and scrim roles keep the baseline
 * dark values.
 */
@TargetApi(34)
internal fun dynamicDarkColorScheme34(colorOf: (Int) -> Int): ColorScheme {
    val primary = colorOf(android.R.color.system_primary_dark)
    return darkColorScheme(
        primary = primary,
        onPrimary = colorOf(android.R.color.system_on_primary_dark),
        primaryContainer = colorOf(android.R.color.system_primary_container_dark),
        onPrimaryContainer = colorOf(android.R.color.system_on_primary_container_dark),
        inversePrimary = colorOf(android.R.color.system_primary_light),
        secondary = colorOf(android.R.color.system_secondary_dark),
        onSecondary = colorOf(android.R.color.system_on_secondary_dark),
        secondaryContainer = colorOf(android.R.color.system_secondary_container_dark),
        onSecondaryContainer = colorOf(android.R.color.system_on_secondary_container_dark),
        tertiary = colorOf(android.R.color.system_tertiary_dark),
        onTertiary = colorOf(android.R.color.system_on_tertiary_dark),
        tertiaryContainer = colorOf(android.R.color.system_tertiary_container_dark),
        onTertiaryContainer = colorOf(android.R.color.system_on_tertiary_container_dark),
        background = colorOf(android.R.color.system_background_dark),
        onBackground = colorOf(android.R.color.system_on_background_dark),
        surface = colorOf(android.R.color.system_surface_dark),
        onSurface = colorOf(android.R.color.system_on_surface_dark),
        surfaceVariant = colorOf(android.R.color.system_surface_variant_dark),
        onSurfaceVariant = colorOf(android.R.color.system_on_surface_variant_dark),
        surfaceTint = primary,
        inverseSurface = colorOf(android.R.color.system_surface_light),
        inverseOnSurface = colorOf(android.R.color.system_on_surface_light),
        outline = colorOf(android.R.color.system_outline_dark),
        outlineVariant = colorOf(android.R.color.system_outline_variant_dark),
        surfaceBright = colorOf(android.R.color.system_surface_bright_dark),
        surfaceDim = colorOf(android.R.color.system_surface_dim_dark),
        surfaceContainerLowest = colorOf(android.R.color.system_surface_container_lowest_dark),
        surfaceContainerLow = colorOf(android.R.color.system_surface_container_low_dark),
        surfaceContainer = colorOf(android.R.color.system_surface_container_dark),
        surfaceContainerHigh = colorOf(android.R.color.system_surface_container_high_dark),
        surfaceContainerHighest = colorOf(android.R.color.system_surface_container_highest_dark),
        primaryFixed = colorOf(android.R.color.system_primary_fixed),
        primaryFixedDim = colorOf(android.R.color.system_primary_fixed_dim),
        onPrimaryFixed = colorOf(android.R.color.system_on_primary_fixed),
        onPrimaryFixedVariant = colorOf(android.R.color.system_on_primary_fixed_variant),
        secondaryFixed = colorOf(android.R.color.system_secondary_fixed),
        secondaryFixedDim = colorOf(android.R.color.system_secondary_fixed_dim),
        onSecondaryFixed = colorOf(android.R.color.system_on_secondary_fixed),
        onSecondaryFixedVariant = colorOf(android.R.color.system_on_secondary_fixed_variant),
        tertiaryFixed = colorOf(android.R.color.system_tertiary_fixed),
        tertiaryFixedDim = colorOf(android.R.color.system_tertiary_fixed_dim),
        onTertiaryFixed = colorOf(android.R.color.system_on_tertiary_fixed),
        onTertiaryFixedVariant = colorOf(android.R.color.system_on_tertiary_fixed_variant),
    )
}

/**
 * Linearly interpolates between two opaque ARGB stops ([from] at `t = 0`, [to] at `t = 1`). Used on
 * API 31–33 to derive the intermediate neutral surface tones (98, 96, 94, 92, 87, 24, 22, 17, 12,
 * 6, 4) between adjacent Monet stops without carrying a full CAM16 solver.
 */
internal fun lerpOpaqueColor(from: Int, to: Int, t: Float): Int {
    val r = lerpChannel((from ushr 16) and 0xFF, (to ushr 16) and 0xFF, t)
    val g = lerpChannel((from ushr 8) and 0xFF, (to ushr 8) and 0xFF, t)
    val b = lerpChannel(from and 0xFF, to and 0xFF, t)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun lerpChannel(a: Int, b: Int, t: Float): Int =
    (a + (b - a) * t + 0.5f).toInt().coerceIn(0, 255)
