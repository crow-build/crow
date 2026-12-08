package crow.ui.node

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import crow.router.Route
import crow.router.RouteSpec
import crow.router.RouteTable
import crow.router.Router
import crow.router.RouterHost
import crow.router.routeConfig
import crow.runtime.EXTRA_SHORTCUT_ID
import crow.runtime.LocalAppHost
import crow.runtime.Ui
import crow.runtime.onShortcutUsed
import crow.signals.untrack
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrowActivityShortcutTest {

    class TestShortcutApp : CrowApplication()

    class DeepLinkCaptureActivity : CrowActivity() {
        val delivered = ArrayList<String>()

        @Ui
        override fun Content() {
            val host = LocalAppHost.current
            host?.onDeepLink { uri -> delivered += uri }
            Box(Modifier.size(80.dp))
        }
    }

    sealed interface TestRoute : Route {
        data object Home : TestRoute {
            override val url: String = "/"
        }

        data class PublicChat(val id: Long) : TestRoute {
            override val url: String = "/chats/$id"
        }

        data object PrivateAdmin : TestRoute {
            override val url: String = "/admin"
        }
    }

    class RouterShortcutActivity : CrowActivity() {
        val router: Router =
            Router(
                RouteTable(
                    initial = TestRoute.Home,
                    pages =
                        listOf(
                            RouteSpec(
                                id = "home",
                                pattern = "/",
                                type = TestRoute.Home::class,
                                config = routeConfig { deepLink = true },
                                decode = { _, _, _ -> TestRoute.Home },
                                identity = { it },
                                render = { _, _ -> },
                            ),
                            RouteSpec(
                                id = "chats/_id",
                                pattern = "/chats/{id}",
                                type = TestRoute.PublicChat::class,
                                config = routeConfig { deepLink = true },
                                decode = { path, _, _ ->
                                    path["id"]?.toLongOrNull()?.let { TestRoute.PublicChat(it) }
                                },
                                identity = { it.id },
                                render = { _, _ -> },
                            ),
                            RouteSpec(
                                id = "admin",
                                pattern = "/admin",
                                type = TestRoute.PrivateAdmin::class,
                                config = routeConfig { deepLink = false },
                                decode = { _, _, _ -> TestRoute.PrivateAdmin },
                                identity = { it },
                                render = { _, _ -> },
                            ),
                        ),
                )
            )

        @Ui
        override fun Content() {
            RouterHost(router = router)
        }
    }

    private fun shortcutIntent(
        uri: String,
        shortcutId: String,
        fromHistory: Boolean = false,
    ): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            putExtra(EXTRA_SHORTCUT_ID, shortcutId)
            if (fromHistory) addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        }

    @Test
    @Config(application = TestShortcutApp::class)
    fun coldStartShortcutDeliversUriAndReportsUsage() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutApp
        val used = ArrayList<String>()
        val unsub = app.processHost.onShortcutUsed { used += it }
        try {
            val intent = shortcutIntent("crow-shortcut://chats/42", "chat:42")
            val ctrl = Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, intent).setup()
            val activity = ctrl.get()

            assertEquals(listOf("crow-shortcut://chats/42"), activity.delivered)
            assertEquals(listOf("chat:42"), used)
            ctrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShortcutApp::class)
    fun warmStartOnNewIntentDeliversUriAndReportsUsage() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutApp
        val used = ArrayList<String>()
        val unsub = app.processHost.onShortcutUsed { used += it }
        try {
            val ctrl = Robolectric.buildActivity(DeepLinkCaptureActivity::class.java).setup()
            val activity = ctrl.get()
            assertTrue(activity.delivered.isEmpty())
            assertTrue(used.isEmpty())

            ctrl.newIntent(shortcutIntent("crow://showcase/glass", "glass"))
            assertEquals(listOf("crow://showcase/glass"), activity.delivered)
            assertEquals(listOf("glass"), used)

            // Same shortcut tapped a second time must still deliver and report usage.
            ctrl.newIntent(shortcutIntent("crow://showcase/glass", "glass"))
            assertEquals(
                listOf("crow://showcase/glass", "crow://showcase/glass"),
                activity.delivered,
            )
            assertEquals(listOf("glass", "glass"), used)

            ctrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShortcutApp::class)
    fun recentsReplayWithFlagLaunchedFromHistoryIsIgnoredColdSavedAndWarm() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutApp
        val used = ArrayList<String>()
        val unsub = app.processHost.onShortcutUsed { used += it }
        try {
            // 1. Cold start from Recents history.
            val historyIntent =
                shortcutIntent("crow-shortcut://chats/9", "chat:9", fromHistory = true)
            val coldCtrl =
                Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, historyIntent)
                    .setup()
            assertTrue(
                coldCtrl.get().delivered.isEmpty(),
                "Recents replay must not deliver shortcut URI on cold start",
            )
            assertTrue(used.isEmpty(), "Recents replay must not report shortcut usage")

            // 2. Warm onNewIntent from Recents history.
            coldCtrl.newIntent(
                shortcutIntent("crow-shortcut://chats/10", "chat:10", fromHistory = true)
            )
            assertTrue(
                coldCtrl.get().delivered.isEmpty(),
                "Recents replay must not deliver shortcut URI on onNewIntent",
            )
            assertTrue(used.isEmpty())
            coldCtrl.pause().stop().destroy()

            // 3. Saved-state restore from Recents history.
            val savedState = Bundle().apply { putString("marker", "restored") }
            val restoreCtrl =
                Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, historyIntent)
                    .create(savedState)
                    .start()
                    .resume()
            assertTrue(
                restoreCtrl.get().delivered.isEmpty(),
                "Recents replay must not deliver shortcut URI on saved-state restore",
            )
            assertTrue(used.isEmpty())
            restoreCtrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShortcutApp::class)
    fun savedStateRestoreNeverReplaysAShortcutOrAPlainDeepLink() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutApp
        val used = ArrayList<String>()
        val unsub = app.processHost.onShortcutUsed { used += it }
        try {
            val savedState = Bundle().apply { putString("marker", "restored") }

            // After process death Android restores the activity with the intent that first created
            // it (no Recents flag when the person taps the app icon): that shortcut was already
            // handled, so its route and usage must not replay.
            val shortcutLaunch = shortcutIntent("crow://showcase/3d-stack", "spatial")
            val shortcutCtrl =
                Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, shortcutLaunch)
                    .create(savedState)
                    .start()
                    .resume()
            assertTrue(
                shortcutCtrl.get().delivered.isEmpty(),
                "A restored shortcut intent must not replay its route",
            )
            assertTrue(used.isEmpty(), "A restored shortcut intent must not report usage again")
            shortcutCtrl.pause().stop().destroy()

            // Plain deep link without EXTRA_SHORTCUT_ID is still NOT replayed on saved-state
            // restore.
            val plainDeepLink = Intent(Intent.ACTION_VIEW, Uri.parse("crow://showcase/glass"))
            val plainCtrl =
                Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, plainDeepLink)
                    .create(savedState)
                    .start()
                    .resume()
            assertTrue(
                plainCtrl.get().delivered.isEmpty(),
                "Plain deep link must not replay on saved-state restore",
            )
            plainCtrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShortcutApp::class)
    fun shortcutRoutesStillRespectRouterDeepLinkOptIn() {
        // 1. Page with deepLink = true opens via crow-shortcut://.
        val allowedIntent = shortcutIntent("crow-shortcut://chats/77", "chat:77")
        val allowedCtrl =
            Robolectric.buildActivity(RouterShortcutActivity::class.java, allowedIntent).setup()
        val opened = untrack { allowedCtrl.get().router.current }
        assertIs<TestRoute.PublicChat>(opened)
        assertEquals(77L, opened.id)

        // 2. Page with deepLink = false is rejected (Decision 2: no bypass).
        allowedCtrl.newIntent(shortcutIntent("crow-shortcut://admin", "admin"))
        val afterBlocked = untrack { allowedCtrl.get().router.current }
        assertEquals(
            TestRoute.PublicChat(77L),
            afterBlocked,
            "Shortcut must not bypass Router.open deepLink = false opt-in",
        )
        allowedCtrl.pause().stop().destroy()

        // 3. Cold start targeting a deepLink = false route stays at initial route.
        val blockedColdIntent = shortcutIntent("crow-shortcut://admin", "admin")
        val blockedColdCtrl =
            Robolectric.buildActivity(RouterShortcutActivity::class.java, blockedColdIntent).setup()
        assertEquals(
            TestRoute.Home,
            untrack { blockedColdCtrl.get().router.current },
            "Cold shortcut targeting deepLink = false route must stay on initial route",
        )
        blockedColdCtrl.pause().stop().destroy()
    }

    @Test
    @Config(application = Application::class)
    fun plainApplicationHandlesShortcutWithoutCrashing() {
        val intent = shortcutIntent("crow://showcase/glass", "glass")
        val ctrl = Robolectric.buildActivity(DeepLinkCaptureActivity::class.java, intent).setup()
        assertEquals(listOf("crow://showcase/glass"), ctrl.get().delivered)
        ctrl.pause().stop().destroy()
    }
}
