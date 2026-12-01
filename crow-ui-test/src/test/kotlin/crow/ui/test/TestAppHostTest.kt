package crow.ui.test

import crow.router.Route
import crow.router.RouteConfig
import crow.router.RouteSpec
import crow.router.RouteTable
import crow.router.Router
import crow.router.RouterHost
import crow.runtime.HostLifecycle
import crow.runtime.LocalAppHost
import crow.runtime.MemoryPressure
import crow.runtime.OrientationLock
import crow.runtime.PermissionStatus
import crow.runtime.SystemBarStyle
import crow.runtime.invokeUi
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.DialogBase
import crow.ui.KeepScreenOn
import crow.ui.Modifier
import crow.ui.ScreenOrientation
import crow.ui.SecureWindow
import crow.ui.SystemBars
import crow.ui.Text
import crow.ui.dp
import crow.ui.permissionState
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TestAppHostTest {
    private object HomeRoute : Route {
        override val url: String = "/"
    }

    private data class ItemRoute(val id: Int) : Route {
        override val url: String = "/item/$id"
    }

    @Test
    fun headlessAppDrivesHostLifecycleConfigPermissionsWindowAndRouterDeepLinks() {
        var dialogOpen by signal(false)
        var playing by signal(false)
        val memoryLog = ArrayList<MemoryPressure>()
        val table =
            RouteTable(
                pages =
                    listOf(
                        RouteSpec(
                            id = "index",
                            pattern = "/",
                            type = HomeRoute::class,
                            decode = { _, _, _ -> HomeRoute },
                            identity = { it },
                            render = { _, scope -> invokeUi({ Text("Home") }, scope) },
                        ),
                        RouteSpec(
                            id = "item/_id",
                            pattern = "/item/{id}",
                            type = ItemRoute::class,
                            config = RouteConfig<ItemRoute>().apply { deepLink = true },
                            decode = { path, _, _ -> path["id"]?.toIntOrNull()?.let(::ItemRoute) },
                            identity = { it.id },
                            render = { route, scope ->
                                invokeUi({ Text("Item ${route.value.id}") }, scope)
                            },
                        ),
                    ),
                initial = HomeRoute,
            )
        val router = Router(table)
        lateinit var cameraPerm: crow.ui.PermissionHandle

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                val host = LocalAppHost.current!!
                host.onMemoryPressure { memoryLog += it }
                cameraPerm = permissionState("android.permission.CAMERA")
                SystemBars(darkIcons = !host.config.isDarkTheme.value)
                KeepScreenOn { playing }
                ScreenOrientation {
                    if (playing) OrientationLock.Landscape else OrientationLock.Unspecified
                }
                RouterHost(router)
                DialogBase(open = dialogOpen, onDismissRequest = { dialogOpen = false }) {
                    SystemBars(statusBar = { SystemBarStyle(darkIcons = false) })
                    SecureWindow()
                    Box(Modifier.size(100.dp)) { Text("Secure Dialog") }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(true, app.windowState.statusBar.darkIcons)
                assertFalse(app.windowState.keepScreenOn)
                assertFalse(app.windowState.secure)
                assertEquals(PermissionStatus.Denied, cameraPerm.status.peek())

                // Dark mode flips theme-driven SystemBars reactively.
                app.setDarkTheme(true)
                assertEquals(false, app.windowState.statusBar.darkIcons)
                app.setDarkTheme(false)
                assertEquals(true, app.windowState.statusBar.darkIcons)

                // Opening modal dialog overrides SystemBars at overlay tier and activates
                // FLAG_SECURE.
                dialogOpen = true
                app.settle()
                assertEquals(false, app.windowState.statusBar.darkIcons)
                assertTrue(app.windowState.secure)

                dialogOpen = false
                app.settle()
                assertEquals(true, app.windowState.statusBar.darkIcons)
                assertFalse(app.windowState.secure)

                // Reactive KeepScreenOn + ScreenOrientation.
                playing = true
                app.frame()
                assertTrue(app.windowState.keepScreenOn)
                assertEquals(OrientationLock.Landscape, app.windowState.orientation)

                // Deep link automatically routes via RouterHost!
                app.openDeepLink("https://crow.dev/item/7")
                app.settle()
                assertEquals(ItemRoute(7), router.current)
                assertTrue(app.findOrNull("Item 7") != null)

                // Permission request & re-check on lifecycle resume.
                app.setPermission(
                    "android.permission.CAMERA",
                    PermissionStatus.Denied,
                    onPromptResult = PermissionStatus.Granted,
                )
                cameraPerm.request()
                app.frame()
                assertEquals(PermissionStatus.Granted, cameraPerm.status.peek())

                app.setLifecycle(HostLifecycle.Background)
                app.setPermission("android.permission.CAMERA", PermissionStatus.PermanentlyDenied)
                app.setLifecycle(HostLifecycle.Active)
                assertEquals(PermissionStatus.PermanentlyDenied, cameraPerm.status.peek())

                // Memory pressure forwarding.
                app.trimMemory(MemoryPressure.Moderate)
                assertEquals(listOf(MemoryPressure.Moderate), memoryLog)
            }
    }
}
