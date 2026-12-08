package crow.ui.node

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import crow.runtime.HostLifecycle
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.MemoryPressure
import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.Ui
import crow.runtime.onPermissionResult
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrowApplicationAndroidTest {

    class SampleStore {
        var count: Int = 0
    }

    class TestCrowApplication : CrowApplication() {
        var initCount: Int = 0
            private set

        @Volatile private var _instance: SampleStore? = null

        val instance: SampleStore
            get() =
                _instance
                    ?: synchronized(this) {
                        _instance
                            ?: run {
                                ensureProcessAttached()
                                initCount++
                                SampleStore().also { _instance = it }
                            }
                    }

        override fun onCreate() {
            super.onCreate()
            instance
        }
    }

    class ScreenActivityA : CrowActivity() {
        var seenProcess: ProcessHost? = null
        var seenStore: SampleStore? = null

        @Ui
        override fun Content() {
            seenProcess = LocalProcessHost.current
            seenStore = (application as? TestCrowApplication)?.instance
            Box(Modifier.size(80.dp))
        }
    }

    class ScreenActivityB : CrowActivity() {
        var seenProcess: ProcessHost? = null

        @Ui
        override fun Content() {
            seenProcess = LocalProcessHost.current
            Box(Modifier.size(80.dp))
        }
    }

    class ForegroundWatchingActivity : CrowActivity() {
        val foregroundSeen = mutableListOf<Boolean>()
        val lifecycleSeen = mutableListOf<HostLifecycle>()

        @Ui
        override fun Content() {
            val process = LocalProcessHost.current
            // A screen that hides revealed secrets when the app leaves the foreground (Raven's
            // vault) must see that happen, although the screen's owner pauses on onStop.
            if (process != null) effect({ process.isForeground.value }) { fg, _ -> foregroundSeen += fg }
            val host = LocalAppHost.current
            if (host != null) effect({ host.lifecycle.value }) { state, _ -> lifecycleSeen += state }
            Box(Modifier.size(80.dp))
        }
    }

    @Test
    @Config(application = TestCrowApplication::class)
    fun screenEffectsSeeTheAppGoToTheBackgroundBeforeTheScreenPauses() {
        val ctrl = Robolectric.buildActivity(ForegroundWatchingActivity::class.java).setup()
        val activity = ctrl.get()
        ctrl.pause().stop()
        ctrl.start().resume()
        assertEquals(listOf(true, false, true), activity.foregroundSeen)
        assertTrue(HostLifecycle.Background in activity.lifecycleSeen, activity.lifecycleSeen.toString())
        ctrl.pause().stop().destroy()
    }

    @Test
    @Config(application = TestCrowApplication::class)
    fun crowApplicationWiresProcessHostForegroundContinuityMemoryAndWarmRecreation() {
        val app = RuntimeEnvironment.getApplication() as TestCrowApplication
        val process = app.processHost

        assertEquals(1, app.initCount)
        assertSame(app, process.androidContext)
        assertSame(process, app.crowProcessHost)
        assertTrue(process.isMainProcess)
        assertFalse(process.isForeground.peek())

        val foregroundHistory = mutableListOf<Boolean>()
        runWithOwner(process.owner) {
            effect({ process.isForeground.value }) { fg, _ ->
                foregroundHistory += fg
            }
        }
        flush()
        assertEquals(listOf(false), foregroundHistory)

        // Activity A starts -> process enters foreground; LocalProcessHost is provided.
        val ctrlA = Robolectric.buildActivity(ScreenActivityA::class.java).setup()
        val actA = ctrlA.get()
        assertSame(process, actA.seenProcess)
        assertSame(process, actA.crowProcessHost)
        assertTrue(process.isForeground.peek())
        assertEquals(listOf(false, true), foregroundHistory)

        // Mutate process-scoped store via Activity A.
        actA.seenStore!!.count = 7

        // Transition Activity A -> Activity B: B starts before A stops -> zero background flicker.
        val ctrlB = Robolectric.buildActivity(ScreenActivityB::class.java).setup()
        assertSame(process, ctrlB.get().seenProcess)
        ctrlA.pause().stop()
        assertTrue(process.isForeground.peek())
        assertEquals(listOf(false, true), foregroundHistory)

        // Activity B stops -> whole app is backgrounded.
        ctrlB.pause().stop()
        assertFalse(process.isForeground.peek())
        assertEquals(listOf(false, true, false), foregroundHistory)

        // Finish Activity A & B, then launch a fresh Activity A in the same warm process:
        // process store survives with count == 7 and initCount stays 1.
        ctrlA.destroy()
        ctrlB.destroy()
        val ctrlA2 = Robolectric.buildActivity(ScreenActivityA::class.java).setup()
        assertEquals(7, ctrlA2.get().seenStore!!.count)
        assertEquals(1, app.initCount)
        assertTrue(process.isForeground.peek())

        // Memory trim levels map cleanly to Moderate vs Critical.
        val memoryEvents = mutableListOf<MemoryPressure>()
        val unsub = process.onMemoryPressure { memoryEvents += it }
        @Suppress("DEPRECATION") app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        @Suppress("DEPRECATION") app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        @Suppress("DEPRECATION") app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        @Suppress("DEPRECATION") app.onLowMemory()
        assertEquals(
            listOf(
                MemoryPressure.Moderate,
                MemoryPressure.Critical,
                MemoryPressure.Critical,
                MemoryPressure.Critical,
            ),
            memoryEvents,
        )
        unsub()

        // Thread-safe capability caching via ProcessKey.
        val key = ProcessKey<String>("crow.test.cap")
        assertNull(process.get(key))
        var created = 0
        val v1 =
            process.getOrPut(key) {
                created++
                "service-1"
            }
        val v2 =
            process.getOrPut(key) {
                created++
                "service-2"
            }
        assertEquals("service-1", v1)
        assertEquals("service-1", v2)
        assertEquals(1, created)
        assertNotNull(process.get(key))

        // Created on a worker, a capability leaves the main thread's current owner alone: the
        // reactive runtime is one-threaded, and the worker must not swap the owner UI builds under.
        val inCreate = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val workerKey = ProcessKey<String>("crow.test.worker-cap")
        crow.signals.root { _ ->
            val screen = crow.signals.currentOwner()
            val worker = Thread {
                process.getOrPut(workerKey) {
                    inCreate.countDown()
                    release.await()
                    "made on a worker"
                }
            }
            worker.start()
            assertTrue(inCreate.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertSame(screen, crow.signals.currentOwner())
            release.countDown()
            worker.join(5_000)
        }
        assertEquals("made on a worker", process.get(workerKey))

        ctrlA2.pause().stop().destroy()
    }

    @Test
    @Config(application = Application::class)
    fun plainApplicationLeavesLocalProcessHostAndContextExtensionNull() {
        val app = RuntimeEnvironment.getApplication()
        assertNull(app.crowProcessHost)
        val ctrl = Robolectric.buildActivity(ScreenActivityA::class.java).setup()
        assertNull(ctrl.get().seenProcess)
        assertNull(ctrl.get().crowProcessHost)
        ctrl.pause().stop().destroy()
    }

    @Test
    @Config(application = TestCrowApplication::class)
    fun androidAppHostReportsPermissionResultsToProcessHostBeforeCallback() {
        val app = RuntimeEnvironment.getApplication() as TestCrowApplication
        val process = app.processHost
        val events = ArrayList<String>()
        val received = ArrayList<Map<String, PermissionStatus>>()
        val unsub = process.onPermissionResult { results ->
            events += "process"
            received += results
        }
        try {
            val ctrl = Robolectric.buildActivity(ScreenActivityA::class.java).setup()
            val activity = ctrl.get()
            var callbackResult: Map<String, PermissionStatus>? = null

            activity.appHost.requestPermissions(
                listOf("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS")
            ) { map ->
                events += "callback"
                callbackResult = map
            }

            // Deliver Android's onRequestPermissionsResult using the first allocated code (0x4400).
            activity.onRequestPermissionsResult(
                0x4400,
                arrayOf("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS"),
                intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_DENIED),
            )

            val expected =
                mapOf(
                    "android.permission.CAMERA" to PermissionStatus.Granted,
                    "android.permission.POST_NOTIFICATIONS" to PermissionStatus.PermanentlyDenied,
                )
            assertEquals(expected, callbackResult)
            assertEquals(listOf(expected), received)
            assertEquals(
                listOf("process", "callback"),
                events,
                "ProcessHost must observe results before caller callback",
            )
            ctrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }
}
