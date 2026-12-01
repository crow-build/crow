package crow.live.android

import android.app.Activity
import android.widget.FrameLayout
import crow.ui.node.CrowView
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The pieces that make `crow dev` work in an app (BUILD-PATHS.md step 3): reloads run the new code
 * (a delta's classes aren't served by the app's loader, which has the old ones), and the agent the
 * starter launches inspects the activity in front.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrowDevStartupTest {

    @Test
    fun theDeltasClassesAreHiddenFromTheAppsLoaderAndEverythingElseIsServed() {
        val app = javaClass.classLoader
        val hiding = HidingParentClassLoader(app, setOf("crow.live.android.CrowDevStartupTest"))
        // The app's loader has this (old) class: hidden, so a delta loader defines its own version.
        assertFailsWith<ClassNotFoundException> {
            hiding.loadClass("crow.live.android.CrowDevStartupTest")
        }
        // Anything outside the delta is the app's own class, so new code shares its types.
        assertSame(CrowDevAgent::class.java, hiding.loadClass(CrowDevAgent::class.java.name))
        assertSame(String::class.java, hiding.loadClass("java.lang.String"))
    }

    @Test
    fun theAgentInspectsTheCrowViewOfTheActivityInFront() {
        val tracker = FrontHostTracker()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = CrowView(activity)
        activity.setContentView(FrameLayout(activity).apply { addView(host) })
        assertNull(tracker.host())

        tracker.onActivityResumed(activity)
        assertSame(host, tracker.host())

        tracker.onActivityDestroyed(activity)
        assertNull(tracker.host())
        assertEquals(null, tracker.host()?.root)
    }
}
