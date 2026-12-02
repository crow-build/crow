package crow.live.android

import android.app.Activity
import android.widget.FrameLayout
import crow.ui.node.CrowView
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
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
    fun aReloadedClassResolvesToItsNewestGenerationAndResourcesComeFromTheApp() {
        val app = javaClass.classLoader
        val name = "crow.live.android.Edited"
        // A loader standing in for an applied delta: it serves its own version of `name`.
        class Delta(val tag: String) : ClassLoader(null) {
            override fun loadClass(n: String, resolve: Boolean): Class<*> =
                if (n == name) if (tag == "gen1") String::class.java else Int::class.java
                else throw ClassNotFoundException(n)
        }
        val routes = mapOf(name to Route(1, Delta("gen1")))
        // A later delta that doesn't ship the class links to generation 1's version, not the app's.
        assertSame(
            String::class.java,
            HidingParentClassLoader(app, setOf("other.Cls"), routes, 2).loadClass(name),
        )
        // A delta that ships it again defines its own: hidden from its parent while it loads.
        assertFailsWith<ClassNotFoundException> {
            HidingParentClassLoader(app, setOf(name), routes, 2).loadClass(name)
        }
        // Once a newer generation replaced it, an older delta's later lookups follow the route.
        assertSame(
            String::class.java,
            HidingParentClassLoader(app, setOf(name), routes, 0).loadClass(name),
        )
        val resource = "crow/live/android/CrowDevStartupTest.class"
        assertEquals(
            app.getResource(resource),
            HidingParentClassLoader(app, emptySet(), routes, 2).getResource(resource),
        )
    }

    @Test
    fun aReloadThatClashesWithOldClassesAsksForARestartAndAnAppErrorDoesNot() {
        val delta = setOf("demo.Item", "demo.HomeKt")
        for (error in
            listOf(
                NoSuchMethodError("demo.Item.next"),
                IllegalStateException("remount failed", IncompatibleClassChangeError("demo.Item")),
                ClassCastException("demo.Item cannot be cast to demo.Item"),
                ArrayStoreException("demo.Item"),
            )) {
            assertTrue(CrowDevAgent.needsRestart(error, delta), error.toString())
        }
        for (error in
            listOf(
                IllegalStateException("boom"),
                ClassCastException("java.lang.String cannot be cast to java.lang.Integer"),
                ExceptionInInitializerError(IllegalStateException("bad config")),
            )) {
            assertFalse(CrowDevAgent.needsRestart(error, delta), error.toString())
        }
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
