package crow.material3

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.derived
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.ui.Unspecified
import crow.ui.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SurfaceTest {
    @Test
    fun contentColorForPairsKnownRolesAndReturnsUnspecifiedOtherwise() {
        val light = lightColorScheme()
        assertEquals(light.onPrimary, light.contentColorFor(light.primary))
        assertEquals(light.onPrimaryContainer, light.contentColorFor(light.primaryContainer))
        assertEquals(light.onSecondary, light.contentColorFor(light.secondary))
        assertEquals(light.onSecondaryContainer, light.contentColorFor(light.secondaryContainer))
        assertEquals(light.onTertiary, light.contentColorFor(light.tertiary))
        assertEquals(light.onTertiaryContainer, light.contentColorFor(light.tertiaryContainer))
        assertEquals(light.onError, light.contentColorFor(light.error))
        assertEquals(light.onErrorContainer, light.contentColorFor(light.errorContainer))
        assertEquals(light.onSurface, light.contentColorFor(light.surface))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceDim))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceBright))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceContainerLowest))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceContainerLow))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceContainer))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceContainerHigh))
        assertEquals(light.onSurface, light.contentColorFor(light.surfaceContainerHighest))
        assertEquals(light.onSurfaceVariant, light.contentColorFor(light.surfaceVariant))
        assertEquals(light.inverseOnSurface, light.contentColorFor(light.inverseSurface))
        assertEquals(light.onBackground, light.contentColorFor(light.background))
        assertEquals(light.onPrimaryFixed, light.contentColorFor(light.primaryFixed))
        assertEquals(light.onPrimaryFixed, light.contentColorFor(light.primaryFixedDim))
        assertEquals(light.onSecondaryFixed, light.contentColorFor(light.secondaryFixed))
        assertEquals(light.onSecondaryFixed, light.contentColorFor(light.secondaryFixedDim))
        assertEquals(light.onTertiaryFixed, light.contentColorFor(light.tertiaryFixed))
        assertEquals(light.onTertiaryFixed, light.contentColorFor(light.tertiaryFixedDim))
        assertEquals(Unspecified, light.contentColorFor(0xFF123456.toInt()))
    }

    @Test
    fun surfaceColorAtElevationUsesSurfaceTint() {
        val customTint = 0xFF00AA55.toInt()
        val scheme = lightColorScheme(surfaceTint = customTint)
        val elevated = scheme.surfaceColorAtElevation(4.dp)
        assertNotEquals(lightColorScheme().surfaceColorAtElevation(4.dp), elevated)
        // Green channel moves toward customTint's high green vs baseline purple.
        val gCustom = (elevated ushr 8) and 0xFF
        val gBaseline = (lightColorScheme().surfaceColorAtElevation(4.dp) ushr 8) and 0xFF
        assertTrue(gCustom > gBaseline)
    }

    @Test
    fun tonalElevationZeroReturnsSurfaceAndHigherElevationsMoveTowardPrimary() {
        val light = lightColorScheme()
        assertEquals(light.surface, light.surfaceColorAtElevation(0.dp))
        assertEquals(light.surface, light.surfaceColorAtElevation((-2).dp))

        val e1 = light.surfaceColorAtElevation(1.dp)
        val e3 = light.surfaceColorAtElevation(3.dp)
        val e8 = light.surfaceColorAtElevation(8.dp)
        assertNotEquals(light.surface, e1)
        assertNotEquals(e1, e3)
        assertNotEquals(e3, e8)

        // All tonal surfaces over an opaque surface stay fully opaque.
        assertEquals(0xFF, (e1 ushr 24) and 0xFF)
        assertEquals(0xFF, (e3 ushr 24) and 0xFF)
        assertEquals(0xFF, (e8 ushr 24) and 0xFF)

        // In light mode, primary (#6750A4) is darker in red than surface (#FEF7FF), so red
        // decreases with elevation.
        fun red(c: Int) = (c ushr 16) and 0xFF
        assertTrue(red(light.surface) > red(e1))
        assertTrue(red(e1) > red(e3))
        assertTrue(red(e3) > red(e8))
    }

    @Test
    fun tonalElevationAndContentColorFollowLiveThemeSwitch() = root { dispose ->
        Reactivity.scheduler = Scheduler.Manual
        val scheme = lightColorScheme()
        val tonal = derived { scheme.surfaceColorAtElevation(3.dp) }
        val content = derived { scheme.contentColorFor(scheme.primaryContainer) }
        val tonalHistory = ArrayList<Int>()
        val contentHistory = ArrayList<Int>()
        renderEffect({ tonal.value }) { v, _ -> tonalHistory += v }
        renderEffect({ content.value }) { v, _ -> contentHistory += v }
        flush()

        val dark = darkColorScheme()
        scheme.applyFrom(dark)
        flush()

        assertEquals(2, tonalHistory.size)
        assertEquals(dark.surfaceColorAtElevation(3.dp), tonalHistory.last())
        assertEquals(
            listOf(lightColorScheme().onPrimaryContainer, dark.onPrimaryContainer),
            contentHistory,
        )
        dispose()
    }

    @Test
    fun compositeOverBlendsAlphaCorrectly() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        assertEquals(white, compositeOver(0x00000000, white))
        assertEquals(black, compositeOver(black, white))
        // 50% black (alpha 128/255) over opaque white -> ~127 gray, opaque.
        val half = compositeOver(0x80000000.toInt(), white)
        assertEquals(0xFF, (half ushr 24) and 0xFF)
        val r = (half ushr 16) and 0xFF
        assertTrue(r in 126..129, "expected ~127, got $r")
    }
}
