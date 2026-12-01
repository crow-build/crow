package crow.ui.test

import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.GlassTone
import crow.ui.LocalSurfaceTone
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.glass
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Glass tones: a known background short-cuts sampling; the sampled value itself is checked on a
 * device.
 */
@RunWith(RobolectricTestRunner::class)
class GlassToneTest {
    @Test
    fun glassOverAKnownBackgroundTakesItsToneWithoutSampling() {
        val onLight = GlassTone(initialLuminance = 0.1f)
        val onDark = GlassTone(initialLuminance = 0.9f)
        headless(widthDp = 200, heightDp = 200) {
                LocalSurfaceTone(0.95f) {
                    Box(Modifier.size(40.dp).glass(shape = CircleShape, tone = onLight))
                }
                LocalSurfaceTone(0.05f) {
                    Box(Modifier.size(40.dp).glass(shape = CircleShape, tone = onDark))
                }
            }
            .use { app ->
                app.settle()
                // The background under the default glass's light tint (8% white).
                assertEquals(
                    0.95f * (1f - 0x14 / 255f) + 0x14 / 255f,
                    onLight.luminance.peek(),
                    0.001f,
                )
                assertTrue(onLight.prefersDarkContent.peek())
                assertFalse(onDark.prefersDarkContent.peek())
            }
    }
}
