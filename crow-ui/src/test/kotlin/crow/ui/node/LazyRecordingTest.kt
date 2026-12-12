package crow.ui.node

import android.graphics.RenderNode
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.height
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LazyRecordingTest {
    private fun HeadlessApp.drawHardware() {
        val frame = RenderNode("lazy-scroll")
        frame.setPosition(0, 0, widthPx, heightPx)
        val canvas = frame.beginRecording()
        try {
            host.draw(canvas)
        } finally {
            frame.endRecording()
        }
    }

    @Test
    fun scrollingReusesRecordingsButContentChangesAndNewItemsStillDraw() {
        val state = LazyListState()
        val draws = IntArray(12)
        var color by signal(1)
        var recorded = 0
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                LazyColumn(Modifier.fillMaxSize(), state = state) {
                    items(12) { index ->
                        Box(
                            Modifier.height(100.dp).drawBehind {
                                // Headless settlement also draws to software. Keep both draws
                                // subscribed to the same inputs, but count only HWUI recordings.
                                val value = if (index == 1) color else 0
                                if (canvas.isHardwareAccelerated) {
                                    draws[index]++
                                    if (index == 1) recorded = value
                                }
                            }
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertEquals(1, recorded)
                for (offset in 1..20) {
                    state.scrollToItem(0, offset)
                    app.settle()
                    app.drawHardware()
                }
                assertEquals(listOf(1, 1, 1), draws.take(3))
                color = 2
                app.settle()
                app.drawHardware()
                assertEquals(2, recorded)
                assertEquals(listOf(1, 2, 1), draws.take(3))

                state.scrollToItem(8)
                app.settle()
                app.drawHardware()
                state.scrollToItem(0)
                app.settle()
                app.drawHardware()
                assertEquals(2, draws[0], "a remounted item gets a new recording")
            }
    }
}
