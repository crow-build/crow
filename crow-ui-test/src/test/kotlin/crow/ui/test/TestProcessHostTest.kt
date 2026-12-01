package crow.ui.test

import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.MemoryPressure
import crow.runtime.PermissionStatus
import crow.runtime.ProcessKey
import crow.runtime.onPermissionResult
import crow.signals.effect
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TestProcessHostTest {

    private class WarmStore {
        var counter by signal(0)
        val trimmed = mutableListOf<MemoryPressure>()
    }

    @Test
    fun headlessProvidesProcessHostAndSupportsWarmRecreationAndCapabilities() {
        val serviceKey = ProcessKey<AutoCloseable>("test.service")
        val fakeKey = ProcessKey<String>("test.fake")
        var serviceClosed = false

        val process =
            TestProcessHost(isDebug = true, isMainProcess = true, processName = "demo.app")
        process.put(fakeKey, "injected-fake")
        val store = WarmStore()
        process.onMemoryPressure { store.trimmed += it }

        val foregroundEvents = mutableListOf<Boolean>()
        val createdService =
            process.getOrPut(serviceKey) {
                AutoCloseable { serviceClosed = true }
            }
        assertSame(createdService, process.get(serviceKey))
        assertEquals("injected-fake", process.getOrPut(fakeKey) { "should-not-run" })

        // First Activity session.
        headless(widthDp = 200, heightDp = 200, density = 1f, processHost = process) {
                val host = LocalProcessHost.current!!
                assertSame(process, host)
                effect({ host.isForeground.value }) { fg, _ -> foregroundEvents += fg }
                Box(Modifier.size(100.dp)) {
                    Text("Count ${store.counter}")
                }
            }
            .use { app ->
                app.settle()
                app.find("Count 0")
                store.counter = 42
                app.settle()
                app.find("Count 42")

                process.setForeground(false)
                app.settle()
                assertEquals(listOf(true, false), foregroundEvents)

                process.trimMemory(MemoryPressure.Critical)
                assertEquals(listOf(MemoryPressure.Critical), store.trimmed)
            }

        // Warm Activity recreation in the same TestProcessHost: store state persists.
        process.setForeground(true)
        headless(widthDp = 200, heightDp = 200, density = 1f, processHost = process) {
                assertSame(process, LocalProcessHost.current)
                Box(Modifier.size(100.dp)) {
                    Text("Count ${store.counter}")
                }
            }
            .use { app ->
                app.settle()
                app.find("Count 42")
            }

        // Without processHost, LocalProcessHost.current defaults to null.
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                assertNull(LocalProcessHost.current)
                Box(Modifier.size(40.dp))
            }
            .use { it.settle() }

        assertFalse(serviceClosed)
        process.close()
        assertTrue(serviceClosed)
        assertNull(process.get(serviceKey))
        flush()
    }

    @Test
    fun headlessTestAppHostForwardsPermissionResultsToTestProcessHost() {
        TestProcessHost().use { process ->
            val observed = ArrayList<Map<String, PermissionStatus>>()
            process.onPermissionResult { observed += it }

            headless(widthDp = 120, heightDp = 120, density = 1f, processHost = process) {
                    val appHost = LocalAppHost.current!!
                    appHost.requestPermission("android.permission.CAMERA") {}
                    Box(Modifier.size(40.dp))
                }
                .use { app ->
                    assertEquals(
                        listOf(mapOf("android.permission.CAMERA" to PermissionStatus.Denied)),
                        observed,
                    )

                    app.setPermission(
                        "android.permission.POST_NOTIFICATIONS",
                        status = PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.PermanentlyDenied,
                    )
                    app.appHost.requestPermission("android.permission.POST_NOTIFICATIONS") {}
                    assertEquals(
                        listOf(
                            mapOf("android.permission.CAMERA" to PermissionStatus.Denied),
                            mapOf(
                                "android.permission.POST_NOTIFICATIONS" to
                                    PermissionStatus.PermanentlyDenied
                            ),
                        ),
                        observed,
                    )

                    // A batch request reports every prompted permission in one map.
                    observed.clear()
                    app.setPermission(
                        "android.permission.CAMERA",
                        status = PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )
                    app.setPermission(
                        "android.permission.RECORD_AUDIO",
                        status = PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Denied,
                    )
                    app.appHost.requestPermissions(
                        listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO")
                    ) {}
                    assertEquals(
                        listOf(
                            mapOf(
                                "android.permission.CAMERA" to PermissionStatus.Granted,
                                "android.permission.RECORD_AUDIO" to PermissionStatus.Denied,
                            )
                        ),
                        observed,
                    )
                }
        }
    }
}
