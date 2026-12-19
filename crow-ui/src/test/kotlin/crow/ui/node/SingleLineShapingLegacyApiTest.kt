package crow.ui.node

import crow.ui.Column
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies API 26–28 keeps using the platform `BoringLayout` / `StaticLayout` path without
 * touching API 29+ shaping APIs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 28])
class SingleLineShapingLegacyApiTest {

    @Test
    fun legacyApisUseLayoutPathAndMeasureCleanly() {
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                Column {
                    Text("Hello legacy Android", style = TextStyle(fontSizeSp = 16f))
                    Text("مرحبا بالعالم", style = TextStyle(fontSizeSp = 16f))
                    Text(
                        "Line one\nLine two",
                        style = TextStyle(fontSizeSp = 16f),
                    )
                }
            }
            .use { app ->
                app.frame()
                val col = app.root.child(0)
                for (i in 0 until col.childCount) {
                    val tn = col.child(i) as TextNode
                    assertFalse(tn.drawsShapedRuns, "API 26–28 must stay on Layout path")
                    assertFalse(tn.hasMeasuredText)
                    assertEquals(0, tn.shapeCount)
                    assertNotNull(tn.currentLayout)
                    assertTrue(tn.measuredWidth > 0)
                    assertTrue(tn.measuredHeight > 0)
                }
            }
    }
}
