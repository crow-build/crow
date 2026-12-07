package crow.runtime

import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Plain-JVM tests exercising [TestProcessHost], [TestAppHost] (including its public
 * [TestAppHost.attachProcessHost] and [TestAppHost.setSplashTimeoutScheduler] hooks), and
 * [TestNavRuntime] with zero Android or Robolectric dependency.
 */
class RuntimeTestHarnessTest {
    @Test
    fun testProcessHostManagesLifecycleCapabilitiesAndAutoCloseableCleanup() {
        var closed = false
        val key = ProcessKey<AutoCloseable>("demo.resource")
        val observedPressures = ArrayList<MemoryPressure>()

        TestProcessHost(
                isDebug = false,
                isMainProcess = true,
                processName = "demo.jvm",
                initialForeground = false,
                dataDir = "/tmp/crow-runtime-test",
            )
            .use { host ->
                assertFalse(host.isDebug)
                assertTrue(host.isMainProcess)
                assertEquals("demo.jvm", host.processName)
                assertEquals("/tmp/crow-runtime-test", host.dataDir)
                assertFalse(host.isForeground.value)

                host.setDebug(true)
                host.setMainProcess(false)
                host.setForeground(true)
                assertTrue(host.isDebug)
                assertFalse(host.isMainProcess)
                assertTrue(host.isForeground.value)

                val stop = host.onMemoryPressure { observedPressures += it }
                host.trimMemory(MemoryPressure.Moderate)
                stop()
                host.trimMemory(MemoryPressure.Critical)
                assertEquals(listOf(MemoryPressure.Moderate), observedPressures)

                val created = host.getOrPut(key) { AutoCloseable { closed = true } }
                assertSame(created, host.get(key))
                assertSame(created, host.getOrPut(key) { error("must reuse cached capability") })
                assertFalse(closed)
            }

        assertTrue(closed, "TestProcessHost.close() must dispose AutoCloseable capabilities")
    }

    @Test
    fun testAppHostForwardsPermissionsViaAttachProcessHostAndRunsSplashTimeouts() {
        TestProcessHost().use { process ->
            val delivered = ArrayList<Map<String, PermissionStatus>>()
            val unsubscribe = process.onPermissionResult { delivered += it }

            var scheduledDelay: Long? = null
            var triggerTimeout: (() -> Unit)? = null
            val appHost =
                TestAppHost(
                    initialDarkTheme = true,
                    initialFontScale = 1.25f,
                    initialDensity = 2f,
                    initialLayoutDirection = LayoutDirection.Rtl,
                    initialReducedMotion = true,
                    initialLocaleTag = "fa-IR",
                    processHost = process,
                    splashTimeoutScheduler = { delayMillis, onTimeout ->
                        scheduledDelay = delayMillis
                        triggerTimeout = onTimeout
                        {}
                    },
                )

            assertTrue(appHost.config.isDarkTheme.value)
            assertEquals(1.25f, appHost.config.fontScale.value)
            assertEquals(2f, appHost.config.density.value)
            assertEquals(LayoutDirection.Rtl, appHost.config.layoutDirection.value)
            assertTrue(appHost.config.reducedMotion.value)
            assertEquals("fa-IR", appHost.config.localeTag.value)

            appHost.setPermission(
                permission = "android.permission.CAMERA",
                status = PermissionStatus.Denied,
                onPromptResult = PermissionStatus.Granted,
            )
            var callbackStatus: PermissionStatus? = null
            appHost.requestPermission("android.permission.CAMERA") { callbackStatus = it }
            assertEquals(PermissionStatus.Granted, callbackStatus)
            assertEquals(
                listOf(mapOf("android.permission.CAMERA" to PermissionStatus.Granted)),
                delivered,
            )

            // Detaching stops forwarding.
            appHost.attachProcessHost(null)
            appHost.requestPermission("android.permission.CAMERA") {}
            assertEquals(1, delivered.size)

            // Public setSplashTimeoutScheduler replaces the scheduler for SplashHold(timeout =
            // ...).
            var replacedDelay: Long? = null
            var replacedTrigger: (() -> Unit)? = null
            appHost.setSplashTimeoutScheduler { delayMillis, onTimeout ->
                replacedDelay = delayMillis
                replacedTrigger = onTimeout
                {}
            }

            val ready = signal(false)
            val dispose = root { d ->
                LocalAppHost(appHost) {
                    appHost.window.registerSplashHold(
                        owner = currentOwner(),
                        timeout = 3.seconds,
                    ) {
                        ready.value
                    }
                }
                d
            }
            flush()
            assertNull(scheduledDelay)
            assertEquals(3_000L, replacedDelay)
            assertTrue(appHost.window.isSplashHeld.value)

            replacedTrigger!!.invoke()
            flush()
            assertFalse(appHost.window.isSplashHeld.value)

            dispose()
            unsubscribe()
        }
    }

    @Test
    fun aCapabilityCreatedOnAWorkerLeavesTheGraphThreadsOwnerAlone() {
        val process = TestProcessHost()
        run {
            val inCreate = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val key = ProcessKey<AutoCloseable>("crow.test.worker-cap")
            root { _ ->
                val screen = currentOwner()
                val worker = Thread {
                    process.getOrPut(key) {
                        inCreate.countDown()
                        release.await()
                        AutoCloseable { closed.set(true) }
                    }
                }
                worker.start()
                assertTrue(inCreate.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // The runtime is one-threaded: a worker creating a capability must not swap the
                // owner this thread is building under.
                assertSame(screen, currentOwner())
                release.countDown()
                worker.join(5_000)
            }
            process.close()
            assertTrue(closed.get(), "a capability made on a worker still closes with the host")
        }
    }
}
