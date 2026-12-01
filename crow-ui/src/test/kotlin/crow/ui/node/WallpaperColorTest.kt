package crow.ui.node

import android.app.WallpaperColors
import android.graphics.Color
import crow.ui.Text
import crow.ui.WallpaperColorMonitor
import crow.ui.test.headless
import crow.ui.wallpaperColor
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The wallpaper seed: its most colorful main color, and `null` where there's nothing to read. */
@RunWith(RobolectricTestRunner::class)
class WallpaperColorTest {

    @Test
    fun theMostColorfulMainColorSeedsNotTheMostCommon() {
        val gray = Color.valueOf(0xFF7A7A7A.toInt())
        val beige = Color.valueOf(0xFFB8A994.toInt())
        val red = Color.valueOf(0xFFD0342C.toInt())
        // A mostly gray photo with a red flower: primary is gray, the seed should be red.
        assertEquals(
            0xFFD0342C.toInt(),
            WallpaperColorMonitor.mostColorful(WallpaperColors(gray, beige, red)),
        )
        assertEquals(
            0xFFB8A994.toInt(),
            WallpaperColorMonitor.mostColorful(WallpaperColors(gray, beige, null)),
        )
        assertNull(WallpaperColorMonitor.mostColorful(null))
    }

    @Test
    fun withoutAProcessHostThereIsNoWallpaperColor() {
        var seen: Int? = 1
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                seen = wallpaperColor().value
                Text("x")
            }
            .use { it.settle() }
        assertNull(seen)
    }
}
