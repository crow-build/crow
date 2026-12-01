package crow.material3

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import crow.color.withAlpha
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.node.CrowView
import crow.ui.setContent
import kotlin.test.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ColorSchemeTest {
    @Before
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun switchingSchemesUpdatesOnlyWhatReadsAChangedRole() = root { dispose ->
        val scheme = lightColorScheme()
        val primaries = ArrayList<Int>()
        val surfaceContainerHighests = ArrayList<Int>()
        var scrimRuns = 0
        var primaryFixedRuns = 0
        renderEffect({ scheme.primary }) { v, _ -> primaries += v }
        renderEffect({ scheme.surfaceContainerHighest }) { v, _ -> surfaceContainerHighests += v }
        renderEffect({ scheme.scrim }) { _, _ -> scrimRuns++ }
        renderEffect({ scheme.primaryFixed }) { _, _ -> primaryFixedRuns++ }
        flush()
        scheme.applyFrom(darkColorScheme()) // dark mode, in place
        flush()
        assertEquals(listOf(0xFF6750A4.toInt(), 0xFFD0BCFF.toInt()), primaries)
        assertEquals(listOf(0xFFE6E0E9.toInt(), 0xFF36343B.toInt()), surfaceContainerHighests)
        assertEquals(1, scrimRuns) // scrim is black in both: its reader never ran again
        assertEquals(1, primaryFixedRuns) // fixed roles keep their tone across light/dark
        dispose()
    }

    @Test
    fun baselineSchemesMatchMaterial3SpecTokensAndFixedInvariance() {
        val light = lightColorScheme()
        val dark = darkColorScheme()

        // New surface hierarchy and tint roles.
        assertEquals(0xFFDED8E1.toInt(), light.surfaceDim)
        assertEquals(0xFFFEF7FF.toInt(), light.surfaceBright)
        assertEquals(0xFFFFFFFF.toInt(), light.surfaceContainerLowest)
        assertEquals(0xFFE6E0E9.toInt(), light.surfaceContainerHighest)
        assertEquals(light.primary, light.surfaceTint)
        assertEquals(light.surface, light.background)
        assertEquals(light.onSurface, light.onBackground)

        assertEquals(0xFF141218.toInt(), dark.surfaceDim)
        assertEquals(0xFF3B383E.toInt(), dark.surfaceBright)
        assertEquals(0xFF0F0D13.toInt(), dark.surfaceContainerLowest)
        assertEquals(0xFF36343B.toInt(), dark.surfaceContainerHighest)
        assertEquals(dark.primary, dark.surfaceTint)
        assertEquals(dark.surface, dark.background)
        assertEquals(dark.onSurface, dark.onBackground)

        // Fixed roles are identical between baseline light and dark schemes.
        assertEquals(0xFFEADDFF.toInt(), light.primaryFixed)
        assertEquals(0xFFD0BCFF.toInt(), light.primaryFixedDim)
        assertEquals(0xFF21005D.toInt(), light.onPrimaryFixed)
        assertEquals(0xFF4F378B.toInt(), light.onPrimaryFixedVariant)
        assertEquals(light.primaryFixed, dark.primaryFixed)
        assertEquals(light.primaryFixedDim, dark.primaryFixedDim)
        assertEquals(light.onPrimaryFixed, dark.onPrimaryFixed)
        assertEquals(light.onPrimaryFixedVariant, dark.onPrimaryFixedVariant)

        assertEquals(0xFFE8DEF8.toInt(), light.secondaryFixed)
        assertEquals(0xFFCCC2DC.toInt(), light.secondaryFixedDim)
        assertEquals(0xFF1D192B.toInt(), light.onSecondaryFixed)
        assertEquals(0xFF4A4458.toInt(), light.onSecondaryFixedVariant)
        assertEquals(light.secondaryFixed, dark.secondaryFixed)
        assertEquals(light.secondaryFixedDim, dark.secondaryFixedDim)
        assertEquals(light.onSecondaryFixed, dark.onSecondaryFixed)
        assertEquals(light.onSecondaryFixedVariant, dark.onSecondaryFixedVariant)

        assertEquals(0xFFFFD8E4.toInt(), light.tertiaryFixed)
        assertEquals(0xFFEFB8C8.toInt(), light.tertiaryFixedDim)
        assertEquals(0xFF31111D.toInt(), light.onTertiaryFixed)
        assertEquals(0xFF633B48.toInt(), light.onTertiaryFixedVariant)
        assertEquals(light.tertiaryFixed, dark.tertiaryFixed)
        assertEquals(light.tertiaryFixedDim, dark.tertiaryFixedDim)
        assertEquals(light.onTertiaryFixed, dark.onTertiaryFixed)
        assertEquals(light.onTertiaryFixedVariant, dark.onTertiaryFixedVariant)
    }

    @Test
    fun applyFromCoversAll48Roles() {
        val target = lightColorScheme()
        val distinct =
            ColorScheme(
                primary = 1,
                onPrimary = 2,
                primaryContainer = 3,
                onPrimaryContainer = 4,
                inversePrimary = 5,
                secondary = 6,
                onSecondary = 7,
                secondaryContainer = 8,
                onSecondaryContainer = 9,
                tertiary = 10,
                onTertiary = 11,
                tertiaryContainer = 12,
                onTertiaryContainer = 13,
                background = 14,
                onBackground = 15,
                surface = 16,
                onSurface = 17,
                surfaceVariant = 18,
                onSurfaceVariant = 19,
                surfaceTint = 20,
                inverseSurface = 21,
                inverseOnSurface = 22,
                error = 23,
                onError = 24,
                errorContainer = 25,
                onErrorContainer = 26,
                outline = 27,
                outlineVariant = 28,
                scrim = 29,
                surfaceBright = 30,
                surfaceDim = 31,
                surfaceContainer = 32,
                surfaceContainerHigh = 33,
                surfaceContainerHighest = 34,
                surfaceContainerLow = 35,
                surfaceContainerLowest = 36,
                primaryFixed = 37,
                primaryFixedDim = 38,
                onPrimaryFixed = 39,
                onPrimaryFixedVariant = 40,
                secondaryFixed = 41,
                secondaryFixedDim = 42,
                onSecondaryFixed = 43,
                onSecondaryFixedVariant = 44,
                tertiaryFixed = 45,
                tertiaryFixedDim = 46,
                onTertiaryFixed = 47,
                onTertiaryFixedVariant = 48,
            )
        target.applyFrom(distinct)
        assertEquals(allRoles(distinct), allRoles(target))
    }

    @Test
    fun rememberSystemColorSchemeFollowsConfigurationChangesLive() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = CrowView(context)
        val light = lightColorScheme()
        val dark = darkColorScheme()
        var mounts = 0
        val owner = host.setContent {
            val scheme = rememberSystemColorScheme(light = light, dark = dark)
            MaterialTheme(colorScheme = scheme) {
                mounts++
                Box(Modifier.background(MaterialTheme.colorScheme.surface))
            }
        }
        try {
            flush()
            val box = host.root!!.child(0)
            assertEquals(1, mounts)
            assertEquals(light.surface, box.background)

            // Switch system configuration to night mode: recolors in place, no remount.
            val nightConfig =
                Configuration(host.resources.configuration).apply {
                    uiMode =
                        (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            Configuration.UI_MODE_NIGHT_YES
                }
            host.dispatchConfigurationChanged(nightConfig)
            flush()
            assertEquals(1, mounts)
            assertEquals(dark.surface, box.background)

            // Switch back to day mode: caller's light scheme was not mutated.
            val dayConfig =
                Configuration(host.resources.configuration).apply {
                    uiMode =
                        (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            Configuration.UI_MODE_NIGHT_NO
                }
            host.dispatchConfigurationChanged(dayConfig)
            flush()
            assertEquals(1, mounts)
            assertEquals(light.surface, box.background)
            assertEquals(0xFFFEF7FF.toInt(), light.surface)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun materialThemeAcceptsLiveColorSchemePropWithoutRemounting() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = CrowView(context)
        val light = lightColorScheme()
        val dark = darkColorScheme()
        var useDark by signal(false)
        var mounts = 0
        val owner = host.setContent {
            MaterialTheme(colorScheme = if (useDark) dark else light) {
                mounts++
                Box(Modifier.background(MaterialTheme.colorScheme.primary))
            }
        }
        try {
            flush()
            val box = host.root!!.child(0)
            assertEquals(1, mounts)
            assertEquals(light.primary, box.background)

            useDark = true
            flush()
            assertEquals(1, mounts)
            assertEquals(dark.primary, box.background)

            useDark = false
            flush()
            assertEquals(1, mounts)
            assertEquals(light.primary, box.background)
            // Original pre-built schemes remain untouched.
            assertEquals(0xFF6750A4.toInt(), light.primary)
            assertEquals(0xFFD0BCFF.toInt(), dark.primary)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun withAlphaReplacesOnlyTheAlpha() {
        assertEquals(0x1A1D1B20, 0xFF1D1B20.toInt().withAlpha(0.10f))
        assertEquals(0x611D1B20, 0x001D1B20.withAlpha(0.38f))
    }

    @Test
    fun applyFromDoesNotSubscribeCallerToSourceScheme() = root { dispose ->
        val trigger = signal(0)
        val source = lightColorScheme()
        val target = darkColorScheme()
        val sourceType = Typography()
        val targetType = Typography()
        var runs = 0

        renderEffect({
            trigger.value
            target.applyFrom(source)
            targetType.applyFrom(sourceType)
        }) { _, _ ->
            runs++
        }
        flush()
        assertEquals(1, runs)

        // Mutating the source scheme or typography later must not re-run the caller's effect.
        source.applyFrom(darkColorScheme())
        sourceType.applyFrom(Typography(bodyLarge = crow.ui.TextStyle(fontSizeSp = 20f)))
        flush()
        assertEquals(1, runs)
        dispose()
    }

    private fun allRoles(s: ColorScheme): List<Int> =
        listOf(
            s.primary,
            s.onPrimary,
            s.primaryContainer,
            s.onPrimaryContainer,
            s.inversePrimary,
            s.secondary,
            s.onSecondary,
            s.secondaryContainer,
            s.onSecondaryContainer,
            s.tertiary,
            s.onTertiary,
            s.tertiaryContainer,
            s.onTertiaryContainer,
            s.background,
            s.onBackground,
            s.surface,
            s.onSurface,
            s.surfaceVariant,
            s.onSurfaceVariant,
            s.surfaceTint,
            s.inverseSurface,
            s.inverseOnSurface,
            s.error,
            s.onError,
            s.errorContainer,
            s.onErrorContainer,
            s.outline,
            s.outlineVariant,
            s.scrim,
            s.surfaceBright,
            s.surfaceDim,
            s.surfaceContainer,
            s.surfaceContainerHigh,
            s.surfaceContainerHighest,
            s.surfaceContainerLow,
            s.surfaceContainerLowest,
            s.primaryFixed,
            s.primaryFixedDim,
            s.onPrimaryFixed,
            s.onPrimaryFixedVariant,
            s.secondaryFixed,
            s.secondaryFixedDim,
            s.onSecondaryFixed,
            s.onSecondaryFixedVariant,
            s.tertiaryFixed,
            s.tertiaryFixedDim,
            s.onTertiaryFixed,
            s.onTertiaryFixedVariant,
        )
}
