package crow.material3

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DynamicColorTest {

    /**
     * Synthetic tonal palette with distinct values per resource ID so every role mapping is
     * verified.
     */
    private fun fakePalette31(): Map<Int, Int> =
        mapOf(
            // Accent 1 (primary)
            android.R.color.system_accent1_0 to 0xFF010000.toInt(),
            android.R.color.system_accent1_100 to 0xFF010090.toInt(),
            android.R.color.system_accent1_200 to 0xFF010080.toInt(),
            android.R.color.system_accent1_600 to 0xFF010040.toInt(),
            android.R.color.system_accent1_700 to 0xFF010030.toInt(),
            android.R.color.system_accent1_800 to 0xFF010020.toInt(),
            android.R.color.system_accent1_900 to 0xFF010010.toInt(),
            // Accent 2 (secondary)
            android.R.color.system_accent2_0 to 0xFF020000.toInt(),
            android.R.color.system_accent2_100 to 0xFF020090.toInt(),
            android.R.color.system_accent2_200 to 0xFF020080.toInt(),
            android.R.color.system_accent2_600 to 0xFF020040.toInt(),
            android.R.color.system_accent2_700 to 0xFF020030.toInt(),
            android.R.color.system_accent2_800 to 0xFF020020.toInt(),
            android.R.color.system_accent2_900 to 0xFF020010.toInt(),
            // Accent 3 (tertiary)
            android.R.color.system_accent3_0 to 0xFF030000.toInt(),
            android.R.color.system_accent3_100 to 0xFF030090.toInt(),
            android.R.color.system_accent3_200 to 0xFF030080.toInt(),
            android.R.color.system_accent3_600 to 0xFF030040.toInt(),
            android.R.color.system_accent3_700 to 0xFF030030.toInt(),
            android.R.color.system_accent3_800 to 0xFF030020.toInt(),
            android.R.color.system_accent3_900 to 0xFF030010.toInt(),
            // Neutral 2 (monotonic gray ramp so interpolated surface tones are strictly ordered)
            android.R.color.system_neutral2_0 to 0xFFFFFFFF.toInt(),
            android.R.color.system_neutral2_10 to 0xFFFCFCFC.toInt(),
            android.R.color.system_neutral2_50 to 0xFFF2F2F2.toInt(),
            android.R.color.system_neutral2_100 to 0xFFE6E6E6.toInt(),
            android.R.color.system_neutral2_200 to 0xFFCCCCCC.toInt(),
            android.R.color.system_neutral2_400 to 0xFF999999.toInt(),
            android.R.color.system_neutral2_500 to 0xFF808080.toInt(),
            android.R.color.system_neutral2_700 to 0xFF4D4D4D.toInt(),
            android.R.color.system_neutral2_800 to 0xFF333333.toInt(),
            android.R.color.system_neutral2_900 to 0xFF1A1A1A.toInt(),
            android.R.color.system_neutral2_1000 to 0xFF000000.toInt(),
        )

    @Test
    fun api31LightMappingMatchesComposeTonalSpec() {
        val p = fakePalette31()
        val s = dynamicLightColorScheme31 { p.getValue(it) }
        val base = lightColorScheme()

        assertEquals(p[android.R.color.system_accent1_600], s.primary)
        assertEquals(p[android.R.color.system_accent1_0], s.onPrimary)
        assertEquals(p[android.R.color.system_accent1_100], s.primaryContainer)
        assertEquals(p[android.R.color.system_accent1_900], s.onPrimaryContainer)
        assertEquals(p[android.R.color.system_accent1_200], s.inversePrimary)
        assertEquals(s.primary, s.surfaceTint)

        assertEquals(p[android.R.color.system_accent2_600], s.secondary)
        assertEquals(p[android.R.color.system_accent2_0], s.onSecondary)
        assertEquals(p[android.R.color.system_accent2_100], s.secondaryContainer)
        assertEquals(p[android.R.color.system_accent2_900], s.onSecondaryContainer)

        assertEquals(p[android.R.color.system_accent3_600], s.tertiary)
        assertEquals(p[android.R.color.system_accent3_0], s.onTertiary)
        assertEquals(p[android.R.color.system_accent3_100], s.tertiaryContainer)
        assertEquals(p[android.R.color.system_accent3_900], s.onTertiaryContainer)

        // Error roles stay baseline.
        assertEquals(base.error, s.error)
        assertEquals(base.onError, s.onError)
        assertEquals(base.errorContainer, s.errorContainer)
        assertEquals(base.onErrorContainer, s.onErrorContainer)

        // Neutral surface roles and monotonic container ramp (lightest -> darkest in light mode).
        assertEquals(s.surface, s.background)
        assertEquals(s.surface, s.surfaceBright)
        assertEquals(p[android.R.color.system_neutral2_900], s.onSurface)
        assertEquals(p[android.R.color.system_neutral2_900], s.onBackground)
        assertEquals(p[android.R.color.system_neutral2_100], s.surfaceVariant)
        assertEquals(p[android.R.color.system_neutral2_700], s.onSurfaceVariant)
        assertEquals(p[android.R.color.system_neutral2_800], s.inverseSurface)
        assertEquals(p[android.R.color.system_neutral2_50], s.inverseOnSurface)
        assertEquals(p[android.R.color.system_neutral2_500], s.outline)
        assertEquals(p[android.R.color.system_neutral2_200], s.outlineVariant)
        assertEquals(p[android.R.color.system_neutral2_1000], s.scrim)

        fun lum(c: Int) = c and 0xFF
        assertTrue(lum(s.surfaceContainerLowest) > lum(s.surface))
        assertTrue(lum(s.surface) > lum(s.surfaceContainerLow))
        assertTrue(lum(s.surfaceContainerLow) > lum(s.surfaceContainer))
        assertTrue(lum(s.surfaceContainer) > lum(s.surfaceContainerHigh))
        assertTrue(lum(s.surfaceContainerHigh) > lum(s.surfaceContainerHighest))
        assertTrue(lum(s.surfaceContainerHighest) > lum(s.surfaceDim))

        // Fixed roles.
        assertEquals(p[android.R.color.system_accent1_100], s.primaryFixed)
        assertEquals(p[android.R.color.system_accent1_200], s.primaryFixedDim)
        assertEquals(p[android.R.color.system_accent1_900], s.onPrimaryFixed)
        assertEquals(p[android.R.color.system_accent1_700], s.onPrimaryFixedVariant)
        assertEquals(p[android.R.color.system_accent2_100], s.secondaryFixed)
        assertEquals(p[android.R.color.system_accent2_200], s.secondaryFixedDim)
        assertEquals(p[android.R.color.system_accent2_900], s.onSecondaryFixed)
        assertEquals(p[android.R.color.system_accent2_700], s.onSecondaryFixedVariant)
        assertEquals(p[android.R.color.system_accent3_100], s.tertiaryFixed)
        assertEquals(p[android.R.color.system_accent3_200], s.tertiaryFixedDim)
        assertEquals(p[android.R.color.system_accent3_900], s.onTertiaryFixed)
        assertEquals(p[android.R.color.system_accent3_700], s.onTertiaryFixedVariant)
    }

    @Test
    fun api31DarkMappingMatchesComposeTonalSpec() {
        val p = fakePalette31()
        val s = dynamicDarkColorScheme31 { p.getValue(it) }
        val base = darkColorScheme()

        assertEquals(p[android.R.color.system_accent1_200], s.primary)
        assertEquals(p[android.R.color.system_accent1_800], s.onPrimary)
        assertEquals(p[android.R.color.system_accent1_700], s.primaryContainer)
        assertEquals(p[android.R.color.system_accent1_100], s.onPrimaryContainer)
        assertEquals(p[android.R.color.system_accent1_600], s.inversePrimary)
        assertEquals(s.primary, s.surfaceTint)

        assertEquals(p[android.R.color.system_accent2_200], s.secondary)
        assertEquals(p[android.R.color.system_accent2_800], s.onSecondary)
        assertEquals(p[android.R.color.system_accent2_700], s.secondaryContainer)
        assertEquals(p[android.R.color.system_accent2_100], s.onSecondaryContainer)

        assertEquals(p[android.R.color.system_accent3_200], s.tertiary)
        assertEquals(p[android.R.color.system_accent3_800], s.onTertiary)
        assertEquals(p[android.R.color.system_accent3_700], s.tertiaryContainer)
        assertEquals(p[android.R.color.system_accent3_100], s.onTertiaryContainer)

        assertEquals(base.error, s.error)
        assertEquals(base.onError, s.onError)
        assertEquals(base.errorContainer, s.errorContainer)
        assertEquals(base.onErrorContainer, s.onErrorContainer)

        assertEquals(s.surface, s.background)
        assertEquals(s.surface, s.surfaceDim)
        assertEquals(p[android.R.color.system_neutral2_100], s.onSurface)
        assertEquals(p[android.R.color.system_neutral2_100], s.onBackground)
        assertEquals(p[android.R.color.system_neutral2_700], s.surfaceVariant)
        assertEquals(p[android.R.color.system_neutral2_200], s.onSurfaceVariant)
        assertEquals(p[android.R.color.system_neutral2_100], s.inverseSurface)
        assertEquals(p[android.R.color.system_neutral2_800], s.inverseOnSurface)
        assertEquals(p[android.R.color.system_neutral2_400], s.outline)
        assertEquals(p[android.R.color.system_neutral2_700], s.outlineVariant)
        assertEquals(p[android.R.color.system_neutral2_1000], s.scrim)

        // Monotonic container ramp (darkest -> lightest in dark mode).
        fun lum(c: Int) = c and 0xFF
        assertTrue(lum(s.surfaceContainerLowest) < lum(s.surface))
        assertTrue(lum(s.surface) < lum(s.surfaceContainerLow))
        assertTrue(lum(s.surfaceContainerLow) < lum(s.surfaceContainer))
        assertTrue(lum(s.surfaceContainer) < lum(s.surfaceContainerHigh))
        assertTrue(lum(s.surfaceContainerHigh) < lum(s.surfaceContainerHighest))
        assertTrue(lum(s.surfaceContainerHighest) < lum(s.surfaceBright))

        // Fixed roles match the light dynamic scheme.
        val light = dynamicLightColorScheme31 { p.getValue(it) }
        assertEquals(light.primaryFixed, s.primaryFixed)
        assertEquals(light.primaryFixedDim, s.primaryFixedDim)
        assertEquals(light.onPrimaryFixed, s.onPrimaryFixed)
        assertEquals(light.onPrimaryFixedVariant, s.onPrimaryFixedVariant)
        assertEquals(light.secondaryFixed, s.secondaryFixed)
        assertEquals(light.secondaryFixedDim, s.secondaryFixedDim)
        assertEquals(light.onSecondaryFixed, s.onSecondaryFixed)
        assertEquals(light.onSecondaryFixedVariant, s.onSecondaryFixedVariant)
        assertEquals(light.tertiaryFixed, s.tertiaryFixed)
        assertEquals(light.tertiaryFixedDim, s.tertiaryFixedDim)
        assertEquals(light.onTertiaryFixed, s.onTertiaryFixed)
        assertEquals(light.onTertiaryFixedVariant, s.onTertiaryFixedVariant)
    }

    @Test
    fun api34SemanticMappingReadsExactSystemResources() {
        // Every resource ID maps to its own distinct sentinel value: (0xFF shl 24) or (id and
        // 0xFFFFFF).
        fun sentinel(id: Int): Int = (0xFF shl 24) or (id and 0xFFFFFF)

        val light = dynamicLightColorScheme34(::sentinel)
        assertEquals(sentinel(android.R.color.system_primary_light), light.primary)
        assertEquals(sentinel(android.R.color.system_on_primary_light), light.onPrimary)
        assertEquals(
            sentinel(android.R.color.system_primary_container_light),
            light.primaryContainer,
        )
        assertEquals(
            sentinel(android.R.color.system_on_primary_container_light),
            light.onPrimaryContainer,
        )
        assertEquals(sentinel(android.R.color.system_primary_dark), light.inversePrimary)
        assertEquals(sentinel(android.R.color.system_primary_light), light.surfaceTint)
        assertEquals(sentinel(android.R.color.system_surface_dark), light.inverseSurface)
        assertEquals(sentinel(android.R.color.system_on_surface_dark), light.inverseOnSurface)
        assertEquals(sentinel(android.R.color.system_surface_dim_light), light.surfaceDim)
        assertEquals(sentinel(android.R.color.system_surface_bright_light), light.surfaceBright)
        assertEquals(
            sentinel(android.R.color.system_surface_container_lowest_light),
            light.surfaceContainerLowest,
        )
        assertEquals(
            sentinel(android.R.color.system_surface_container_highest_light),
            light.surfaceContainerHighest,
        )
        assertEquals(sentinel(android.R.color.system_primary_fixed), light.primaryFixed)
        assertEquals(sentinel(android.R.color.system_primary_fixed_dim), light.primaryFixedDim)
        assertEquals(sentinel(android.R.color.system_on_primary_fixed), light.onPrimaryFixed)
        assertEquals(
            sentinel(android.R.color.system_on_primary_fixed_variant),
            light.onPrimaryFixedVariant,
        )
        assertEquals(lightColorScheme().error, light.error)
        assertEquals(lightColorScheme().scrim, light.scrim)

        val dark = dynamicDarkColorScheme34(::sentinel)
        assertEquals(sentinel(android.R.color.system_primary_dark), dark.primary)
        assertEquals(sentinel(android.R.color.system_on_primary_dark), dark.onPrimary)
        assertEquals(sentinel(android.R.color.system_primary_container_dark), dark.primaryContainer)
        assertEquals(
            sentinel(android.R.color.system_on_primary_container_dark),
            dark.onPrimaryContainer,
        )
        assertEquals(sentinel(android.R.color.system_primary_light), dark.inversePrimary)
        assertEquals(sentinel(android.R.color.system_primary_dark), dark.surfaceTint)
        assertEquals(sentinel(android.R.color.system_surface_light), dark.inverseSurface)
        assertEquals(sentinel(android.R.color.system_on_surface_light), dark.inverseOnSurface)
        assertEquals(sentinel(android.R.color.system_surface_dim_dark), dark.surfaceDim)
        assertEquals(sentinel(android.R.color.system_surface_bright_dark), dark.surfaceBright)
        assertEquals(
            sentinel(android.R.color.system_surface_container_lowest_dark),
            dark.surfaceContainerLowest,
        )
        assertEquals(
            sentinel(android.R.color.system_surface_container_highest_dark),
            dark.surfaceContainerHighest,
        )
        assertEquals(sentinel(android.R.color.system_secondary_fixed), dark.secondaryFixed)
        assertEquals(sentinel(android.R.color.system_tertiary_fixed_dim), dark.tertiaryFixedDim)
        assertEquals(darkColorScheme().error, dark.error)
        assertEquals(darkColorScheme().scrim, dark.scrim)
    }

    @Test
    @Config(sdk = [30])
    fun belowApi31FallsBackToBaseline() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dynLight = dynamicLightColorScheme(context)
        val dynDark = dynamicDarkColorScheme(context)
        val baseLight = lightColorScheme()
        val baseDark = darkColorScheme()

        assertEquals(baseLight.primary, dynLight.primary)
        assertEquals(baseLight.surface, dynLight.surface)
        assertEquals(baseLight.surfaceContainerHighest, dynLight.surfaceContainerHighest)
        assertEquals(baseLight.primaryFixed, dynLight.primaryFixed)

        assertEquals(baseDark.primary, dynDark.primary)
        assertEquals(baseDark.surface, dynDark.surface)
        assertEquals(baseDark.surfaceContainerHighest, dynDark.surfaceContainerHighest)
        assertEquals(baseDark.primaryFixed, dynDark.primaryFixed)
    }

    @Test
    @Config(sdk = [31])
    fun api31ResolvesSystemTonalResourcesWithoutThrowing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val light = dynamicLightColorScheme(context)
        val dark = dynamicDarkColorScheme(context)
        assertEquals(context.getColor(android.R.color.system_accent1_600), light.primary)
        assertEquals(context.getColor(android.R.color.system_accent1_200), dark.primary)
    }

    @Test
    @Config(sdk = [34])
    fun api34ResolvesSystemSemanticResourcesWithoutThrowing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val light = dynamicLightColorScheme(context)
        val dark = dynamicDarkColorScheme(context)
        assertEquals(context.getColor(android.R.color.system_primary_light), light.primary)
        assertEquals(
            context.getColor(android.R.color.system_surface_container_highest_light),
            light.surfaceContainerHighest,
        )
        assertEquals(context.getColor(android.R.color.system_primary_dark), dark.primary)
        assertEquals(
            context.getColor(android.R.color.system_surface_container_highest_dark),
            dark.surfaceContainerHighest,
        )
    }
}
