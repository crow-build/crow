package crow.ui.node

import android.graphics.PathMeasure
import android.os.Looper
import crow.ui.Box
import crow.ui.DrawPath
import crow.ui.Modifier
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.StrokeJoin
import crow.ui.UiClock
import crow.ui.UiThread
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.size
import crow.ui.test.TestProcessHost
import crow.ui.test.headless
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NodeSeamsTest {

    @Test
    fun drawPathBuildsReusableGeometryAndDrawsInHeadless() {
        val path = DrawPath()
        path.moveTo(0f, 0f)
        path.lineTo(30f, 0f)
        path.lineTo(30f, 40f)
        assertEquals(70f, PathMeasure(path.asAndroidPath(), false).length, 0.05f)

        // Reuse the same instance across reset() with per-corner rounded rect.
        path.reset()
        path.addRoundRect(
            left = 0f,
            top = 0f,
            right = 40f,
            bottom = 20f,
            topLeftRadius = 10f,
            topRightRadius = 2f,
            bottomRightRadius = 2f,
            bottomLeftRadius = 10f,
        )
        assertTrue(PathMeasure(path.asAndroidPath(), false).length > 80f)

        var drawn = false
        headless {
            Box(
                Modifier.size(48.dp).drawBehind {
                    drawPath(
                        path,
                        0xFF3366FF.toInt(),
                        Stroke(2f, StrokeCap.Round, StrokeJoin.Round),
                    )
                    drawn = true
                }
            )
        }
            .use { app ->
                app.frame()
                val out = File.createTempFile("crow-drawpath-", ".png")
                try {
                    app.png(out)
                    assertTrue(out.length() > 0L)
                } finally {
                    out.delete()
                }
            }
        assertTrue(drawn, "Expected drawPath(DrawPath, ...) to execute inside drawBehind")
    }

    @Test
    fun uiClockAndUiThreadScheduleAndCancelCleanly() {
        assertTrue(UiClock.epochMillis() > 0L)
        assertTrue(UiClock.uptimeMillis() >= 0L)

        var immediateRan = false
        UiThread.post { immediateRan = true }
        assertTrue(
            immediateRan,
            "UiThread.post should run synchronously when already on main thread",
        )

        var cancelledFired = false
        val cancel = UiThread.postDelayed(50L) { cancelledFired = true }
        cancel()
        cancel() // idempotent

        var delayedFired = false
        UiThread.postDelayed(50L) { delayedFired = true }
        shadowOf(Looper.getMainLooper()).idleFor(60L, TimeUnit.MILLISECONDS)

        assertTrue(!cancelledFired, "Cancelled delayed callback must not fire")
        assertTrue(delayedFired, "Scheduled delayed callback should fire after delay")

        val dispatched = runBlocking {
            withContext(UiThread.dispatcher) { Looper.myLooper() === Looper.getMainLooper() }
        }
        assertTrue(dispatched, "UiThread.dispatcher must run on the main thread")
    }

    @Test
    fun processHostDataDirDefaultsToNullAndAcceptsOverrideInTests() {
        TestProcessHost().use { defaultHost ->
            assertNull(defaultHost.dataDir)
        }
        TestProcessHost(dataDir = "/tmp/crow-test-data").use { customHost ->
            assertEquals("/tmp/crow-test-data", customHost.dataDir)
        }
    }
}
