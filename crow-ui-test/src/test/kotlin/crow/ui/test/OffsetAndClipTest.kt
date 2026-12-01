package crow.ui.test

import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Text
import crow.ui.clickable
import crow.ui.clipInsets
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.offset
import crow.ui.size
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `Modifier.offset { }` and `Modifier.clipInsets { }`: layer-phase geometry that input follows. */
@RunWith(RobolectricTestRunner::class)
class OffsetAndClipTest {
    @Test
    fun anOffsetNodeIsTappedAndFoundWhereItIsDrawn() {
        val dy = signal(0f)
        var taps = 0
        headless {
            Column(
                Modifier.fillMaxSize()
            ) { // taps reach children only inside their parent's bounds
                Box(
                    Modifier.size(100.dp, 50.dp)
                        .offset { Offset(0f, dy.value) }
                        .clickable { taps++ }
                ) {
                    Text("Moved")
                }
            }
        }
            .use { app ->
                app.settle()
                val before = app.find("Moved")
                dy.value = 200f * app.density // 200 dp down, in px
                app.settle()
                val after = app.find("Moved")
                assertEquals(before.top + 200f, after.top, 0.5f)
                app.tap(20f, before.top + 10f)
                assertEquals(0, taps, "the old place no longer takes taps")
                app.tap(20f, after.top + 10f)
                assertEquals(1, taps)
            }
    }

    @Test
    fun aClippedPartIsNotHitAndTheVisiblePartIs() {
        val cut = signal(0f)
        var taps = 0
        headless {
            Box(
                Modifier.size(100.dp, 100.dp).clipInsets { bottom = cut.value }.clickable { taps++ }
            ) {
                Text("Bar")
            }
        }
            .use { app ->
                app.settle()
                app.tap(20f, 90f)
                assertEquals(1, taps)
                cut.value = 50f * app.density
                app.settle()
                app.tap(20f, 90f)
                assertEquals(1, taps, "the cut-away bottom half takes no taps")
                app.tap(20f, 30f)
                assertEquals(2, taps)
            }
    }
}
