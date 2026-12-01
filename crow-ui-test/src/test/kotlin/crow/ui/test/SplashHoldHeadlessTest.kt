@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.test

import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.SplashHold
import crow.ui.Text
import crow.ui.dp
import crow.ui.size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplashHoldHeadlessTest {
    @Test
    fun splashHoldInContentHoldsAndReleasesWithZeroReactiveLeaks() {
        val ready = signal(false)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                SplashHold(until = { ready.value }, timeout = 3.seconds)
                Box(Modifier.size(120.dp)) { Text("Home") }
            }
            .use { app ->
                assertTrue(app.appHost.window.hasSplashHold)
                assertTrue(app.appHost.window.isSplashHeld.value)
                assertEquals(1, subscriberCount(ready))

                ready.value = true
                app.frame(dtMillis = 0L)
                assertFalse(app.appHost.window.isSplashHeld.value)
                assertEquals(
                    0,
                    subscriberCount(ready),
                    "SplashHold must detach all subscribers after release",
                )
            }
        assertEquals(0, subscriberCount(ready))
    }

    @Test
    fun chainedSplashHoldInSameFlushKeepsSplashUpThenReleasesWithZeroLeaks() {
        val ready = signal(false)
        val chainedReady = signal(false)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                SplashHold(until = { ready.value }, timeout = 3.seconds)
                if (ready.value) {
                    SplashHold(until = { chainedReady.value }, timeout = 3.seconds)
                    Box(Modifier.size(120.dp)) { Text("Loaded") }
                }
            }
            .use { app ->
                assertTrue(app.appHost.window.hasSplashHold)
                assertTrue(app.appHost.window.isSplashHeld.value)
                // 1 from SplashHold + 1 from the `if (ready.value)` branch.
                assertEquals(2, subscriberCount(ready))

                // Flip first hold -> `if` mounts second hold in the same flush -> splash stays up!
                ready.value = true
                app.frame(dtMillis = 0L)
                assertTrue(app.findOrNull("Loaded") != null)
                assertTrue(app.appHost.window.isSplashHeld.value)
                assertEquals(1, subscriberCount(chainedReady))

                // Flip second hold -> splash releases and detaches both holds' subscriptions.
                chainedReady.value = true
                app.frame(dtMillis = 0L)
                assertFalse(app.appHost.window.isSplashHeld.value)
                assertEquals(
                    1,
                    subscriberCount(ready),
                    "Only the live `if` branch remains subscribed",
                )
                assertEquals(0, subscriberCount(chainedReady))
            }
        assertEquals(0, subscriberCount(ready))
        assertEquals(0, subscriberCount(chainedReady))
    }

    @Test
    fun splashHoldTimeoutReleasesInHeadlessWithZeroReactiveLeaks() {
        val stuck = signal(false)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                SplashHold(until = { stuck.value }, timeout = 500.milliseconds)
                Box(Modifier.size(120.dp)) { Text("Main") }
            }
            .use { app ->
                assertTrue(app.appHost.window.isSplashHeld.value)
                assertEquals(1, subscriberCount(stuck))

                app.frame(dtMillis = 400L)
                assertTrue(app.appHost.window.isSplashHeld.value)

                app.frame(dtMillis = 150L)
                assertFalse(app.appHost.window.isSplashHeld.value)
                assertEquals(0, subscriberCount(stuck))
            }
    }
}
