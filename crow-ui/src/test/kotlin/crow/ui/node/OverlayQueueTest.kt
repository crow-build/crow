package crow.ui.node

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import crow.runtime.OverlayQueueState
import crow.runtime.QueueResult
import crow.signals.Crow
import crow.signals.flush
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Overlay
import crow.ui.OverlayProperties
import crow.ui.Text
import crow.ui.androidTimeoutScaler
import crow.ui.fillMaxSize
import crow.ui.overlayQueueState
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class OverlayQueueTest {

    @Test
    @Config(sdk = [34])
    fun androidTimeoutScalerMatchesAccessibilityManager() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val scaler = androidTimeoutScaler(context)

        val expectedPlain =
            am.getRecommendedTimeoutMillis(
                    4000,
                    AccessibilityManager.FLAG_CONTENT_TEXT or
                        AccessibilityManager.FLAG_CONTENT_ICONS,
                )
                .milliseconds
        val expectedControls =
            am.getRecommendedTimeoutMillis(
                    4000,
                    AccessibilityManager.FLAG_CONTENT_TEXT or
                        AccessibilityManager.FLAG_CONTENT_ICONS or
                        AccessibilityManager.FLAG_CONTENT_CONTROLS,
                )
                .milliseconds

        assertEquals(expectedPlain, scaler(4.seconds, false))
        assertEquals(expectedControls, scaler(4.seconds, true))
        assertEquals(Duration.ZERO, scaler(Duration.ZERO, false))
        assertEquals(Duration.INFINITE, scaler(Duration.INFINITE, true))
    }

    @Test
    @Config(sdk = [28])
    fun androidTimeoutScalerFallsBackBelowApi29() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scaler = androidTimeoutScaler(context)

        assertEquals(4.seconds, scaler(4.seconds, false))
        assertEquals(10.seconds, scaler(10.seconds, true))
    }

    @Test
    @Config(sdk = [34])
    fun overlayQueueStateDrivesOverlayInHeadlessHost() {
        lateinit var queue: OverlayQueueState<String>
        headless {
            queue = overlayQueueState()
            Box(Modifier.fillMaxSize()) {
                Text("Main")
                Overlay(
                    open = queue.current.value != null,
                    onDismissRequest = { queue.dismiss() },
                    properties =
                        OverlayProperties(
                            modal = false,
                            dismissOnBack = false,
                            dismissOnOutsideTap = false,
                        ),
                ) {
                    Text(queue.current.value ?: "")
                }
            }
        }
            .use { app ->
                assertNotNull(queue.timeoutScaler)
                assertNull(app.findOrNull("Saved"))

                val scope = CoroutineScope(Dispatchers.Crow)
                var result: QueueResult? = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    result = queue.show("Saved", duration = null)
                }
                app.settle()
                assertNotNull(app.findOrNull("Saved"))

                queue.dismiss(QueueResult.ActionPerformed)
                flush()
                app.settle()

                assertEquals(QueueResult.ActionPerformed, result)
                assertNull(app.findOrNull("Saved"))
            }
    }
}
