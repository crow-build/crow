package crow.runtime

import crow.signals.Owner
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking

@OptIn(SignalInspection::class)
class PermissionsTest {

    private class FakePermissionHost : AppHost {
        val lifecycleSignal = signal(HostLifecycle.Active)
        private val statuses = LinkedHashMap<String, PermissionStatus>()
        var pendingSingleCallback: ((PermissionStatus) -> Unit)? = null
        var pendingBatchCallback: ((Map<String, PermissionStatus>) -> Unit)? = null
        var deferCallbacks: Boolean = false

        override val config: SystemConfig =
            object : SystemConfig {
                override val isDarkTheme = signal(false)
                override val fontScale = signal(1f)
                override val density = signal(1f)
                override val layoutDirection = signal(LayoutDirection.Ltr)
                override val reducedMotion = signal(false)
                override val localeTag = signal("en-US")
            }
        override val lifecycle = lifecycleSignal
        override val window: WindowController =
            object : WindowController {
                override val state = signal(ResolvedWindowState())

                override fun registerSystemBars(
                    owner: Owner?,
                    layer: Long,
                    statusBar: () -> SystemBarStyle,
                    navigationBar: () -> SystemBarStyle,
                ) = {}

                override fun registerOrientation(
                    owner: Owner?,
                    layer: Long,
                    lock: () -> OrientationLock,
                ) = {}

                override fun registerKeepScreenOn(owner: Owner?, enabled: () -> Boolean) = {}

                override fun registerSecure(owner: Owner?, enabled: () -> Boolean) = {}
            }

        override fun onDeepLink(handler: (String) -> Unit): () -> Unit = {}

        override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit = {}

        fun setStatus(permission: String, status: PermissionStatus) {
            statuses[permission] = status
        }

        override fun checkPermission(permission: String): PermissionStatus =
            statuses[permission] ?: PermissionStatus.Denied

        override fun requestPermission(permission: String, onResult: (PermissionStatus) -> Unit) {
            if (deferCallbacks) {
                pendingSingleCallback = { status ->
                    statuses[permission] = status
                    onResult(status)
                }
            } else {
                onResult(checkPermission(permission))
            }
        }

        override fun requestPermissions(
            permissions: List<String>,
            onResult: (Map<String, PermissionStatus>) -> Unit,
        ) {
            if (deferCallbacks) {
                pendingBatchCallback = { map ->
                    statuses.putAll(map)
                    onResult(map)
                }
            } else {
                onResult(permissions.associateWith { checkPermission(it) })
            }
        }
    }

    @Test
    fun awaitPermissionAndBatchPermissionsAreCancellationSafe(): Unit = runBlocking {
        val host = FakePermissionHost()
        host.setStatus("android.permission.CAMERA", PermissionStatus.Granted)
        host.setStatus("android.permission.RECORD_AUDIO", PermissionStatus.Denied)

        assertEquals(PermissionStatus.Granted, host.awaitPermission("android.permission.CAMERA"))
        val batch =
            host.awaitPermissions("android.permission.CAMERA", "android.permission.RECORD_AUDIO")
        assertEquals(
            mapOf(
                "android.permission.CAMERA" to PermissionStatus.Granted,
                "android.permission.RECORD_AUDIO" to PermissionStatus.Denied,
            ),
            batch,
        )

        // Deferred prompt cancelled before OS responds: late callback must not throw.
        host.deferCallbacks = true
        val job = async { host.awaitPermission("android.permission.CAMERA") }
        // Let coroutine reach suspension point.
        while (host.pendingSingleCallback == null) {
            kotlinx.coroutines.yield()
        }
        job.cancelAndJoin()
        host.pendingSingleCallback?.invoke(PermissionStatus.Denied)
    }

    @Test
    fun permissionStatePreservesPermanentlyDeniedAndAutoRefreshesOnResumeWithoutLeaks() {
        val host = FakePermissionHost()
        host.setStatus("android.permission.POST_NOTIFICATIONS", PermissionStatus.PermanentlyDenied)

        var state: PermissionState? = null
        val dummyScope =
            object : UiScope {
                override fun openRegion(): UiRegion = error("not used")
            }
        val dispose = root { d ->
            LocalAppHost(host) {
                invokeUi(
                    { state = rememberPermissionState("android.permission.POST_NOTIFICATIONS") },
                    dummyScope,
                )
            }
            d
        }

        val perm = state!!
        assertEquals(PermissionStatus.PermanentlyDenied, perm.status.peek())
        assertTrue(perm.isPermanentlyDenied)
        assertFalse(perm.isGranted)

        // Simulate OS returning Denied from checkSelfPermission while PermanentlyDenied was
        // recorded:
        // refresh() preserves PermanentlyDenied until user grants in Settings.
        host.setStatus("android.permission.POST_NOTIFICATIONS", PermissionStatus.Denied)
        host.lifecycleSignal.value = HostLifecycle.Background
        flush()
        host.lifecycleSignal.value = HostLifecycle.Active
        flush()
        assertEquals(PermissionStatus.PermanentlyDenied, perm.status.peek())

        // User grants permission in Settings and returns to foreground -> auto-refreshes to
        // Granted!
        host.setStatus("android.permission.POST_NOTIFICATIONS", PermissionStatus.Granted)
        host.lifecycleSignal.value = HostLifecycle.Background
        flush()
        host.lifecycleSignal.value = HostLifecycle.Active
        flush()
        assertTrue(perm.isGranted)
        assertEquals(PermissionStatus.Granted, perm.status.peek())

        // Disposing owner leaves zero leaked subscribers on host.lifecycle.
        dispose()
        assertEquals(0, subscriberCount(host.lifecycleSignal))
    }

    @Test
    fun processHostPermissionHookDeliversUnregistersOnOwnerDisposeAndClearsOnProcessClose() {
        val process =
            object : ProcessHost, AutoCloseable {
                override val isDebug: Boolean = true
                override val isMainProcess: Boolean = true
                override val processName: String = "crow.test"
                override val isForeground = signal(true)
                override val owner: Owner =
                    crow.signals.detachedRoot { crow.signals.currentOwner()!! }
                private val caps = LinkedHashMap<ProcessKey<*>, Any>()

                override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit = {}

                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
                    val existing = caps[key]
                    if (existing != null) return existing as T
                    val created =
                        crow.signals.runWithOwner(owner) {
                            val value = create()
                            if (value is AutoCloseable) crow.signals.onCleanup { value.close() }
                            value
                        }
                    caps[key] = created
                    return created
                }

                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> get(key: ProcessKey<T>): T? = caps[key] as? T

                override fun close() {
                    owner.dispose()
                    caps.clear()
                }
            }

        // Reporting before anyone subscribes is a safe no-op.
        process.reportPermissionResult(
            mapOf("android.permission.CAMERA" to PermissionStatus.Granted)
        )

        val globalSeen = ArrayList<Map<String, PermissionStatus>>()
        val scopedSeen = ArrayList<Map<String, PermissionStatus>>()
        val unsubGlobal = process.onPermissionResult { globalSeen += it }
        val disposeChild = root { d ->
            process.onPermissionResult { scopedSeen += it }
            d
        }

        // Empty map is ignored.
        process.reportPermissionResult(emptyMap())
        assertTrue(globalSeen.isEmpty())
        assertTrue(scopedSeen.isEmpty())

        val batch =
            mapOf(
                "android.permission.CAMERA" to PermissionStatus.Granted,
                "android.permission.POST_NOTIFICATIONS" to PermissionStatus.PermanentlyDenied,
            )
        process.reportPermissionResult(batch)
        assertEquals(listOf(batch), globalSeen)
        assertEquals(listOf(batch), scopedSeen)

        // Child owner disposal unsubscribes only the child listener.
        disposeChild()
        val second = mapOf("android.permission.CAMERA" to PermissionStatus.Denied)
        process.reportPermissionResult(second)
        assertEquals(listOf(batch, second), globalSeen)
        assertEquals(listOf(batch), scopedSeen)

        // Explicit unsubscribe stops further deliveries.
        unsubGlobal()
        process.reportPermissionResult(
            mapOf("android.permission.CAMERA" to PermissionStatus.Granted)
        )
        assertEquals(listOf(batch, second), globalSeen)

        // Process owner disposal clears active hub listeners.
        val afterClose = ArrayList<Map<String, PermissionStatus>>()
        process.onPermissionResult { afterClose += it }
        process.close()
        process.reportPermissionResult(
            mapOf("android.permission.CAMERA" to PermissionStatus.Granted)
        )
        assertTrue(afterClose.isEmpty())
    }
}
