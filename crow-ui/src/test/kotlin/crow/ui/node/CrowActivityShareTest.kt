package crow.ui.node

import android.app.Application
import android.content.Intent
import android.os.Bundle
import crow.runtime.EXTRA_SHARE_TOKEN
import crow.runtime.Ui
import crow.runtime.onShareToken
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrowActivityShareTest {

    class TestShareApp : CrowApplication()

    class ShareHostActivity : CrowActivity() {
        @Ui
        override fun Content() {
            Box(Modifier.size(80.dp))
        }
    }

    private fun shareTokenIntent(token: String, fromHistory: Boolean = false): Intent =
        Intent(Intent.ACTION_MAIN).apply {
            putExtra(EXTRA_SHARE_TOKEN, token)
            if (fromHistory) addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        }

    @Test
    @Config(application = TestShareApp::class)
    fun coldFreshLaunchAndWarmOnNewIntentDeliverShareToken() {
        val app = RuntimeEnvironment.getApplication() as TestShareApp
        val tokens = ArrayList<String>()
        val unsub = app.processHost.onShareToken { tokens += it }
        try {
            val ctrl =
                Robolectric.buildActivity(
                        ShareHostActivity::class.java,
                        shareTokenIntent("cold-tok-1"),
                    )
                    .setup()
            assertEquals(listOf("cold-tok-1"), tokens)

            ctrl.newIntent(shareTokenIntent("warm-tok-2"))
            assertEquals(listOf("cold-tok-1", "warm-tok-2"), tokens)

            ctrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShareApp::class)
    fun recentsReplayWithFlagLaunchedFromHistoryNeverDeliversToken() {
        val app = RuntimeEnvironment.getApplication() as TestShareApp
        val tokens = ArrayList<String>()
        val unsub = app.processHost.onShareToken { tokens += it }
        try {
            val historyIntent = shareTokenIntent("recents-tok-1", fromHistory = true)

            // 1. Cold start with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            val coldCtrl =
                Robolectric.buildActivity(ShareHostActivity::class.java, historyIntent).setup()
            assertTrue(tokens.isEmpty(), "Recents cold launch must never deliver share token")

            // 2. Warm onNewIntent with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            coldCtrl.newIntent(shareTokenIntent("recents-tok-2", fromHistory = true))
            assertTrue(tokens.isEmpty(), "Recents warm onNewIntent must never deliver share token")
            coldCtrl.pause().stop().destroy()

            // 3. Saved-state restore with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            val saved = Bundle().apply { putString("marker", "restored") }
            val restoreCtrl =
                Robolectric.buildActivity(ShareHostActivity::class.java, historyIntent)
                    .create(saved)
                    .start()
                    .resume()
            assertTrue(tokens.isEmpty(), "Recents restore must never deliver share token")
            restoreCtrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = TestShareApp::class)
    fun savedStateRestoreNeverReplaysShareTokenEvenWithoutHistoryFlag() {
        val app = RuntimeEnvironment.getApplication() as TestShareApp
        val tokens = ArrayList<String>()
        val unsub = app.processHost.onShareToken { tokens += it }
        try {
            val saved = Bundle().apply { putString("marker", "restored") }
            val ctrl =
                Robolectric.buildActivity(
                        ShareHostActivity::class.java,
                        shareTokenIntent("restore-tok-1"),
                    )
                    .create(saved)
                    .start()
                    .resume()
            assertTrue(tokens.isEmpty(), "Saved-state restore must never replay share token")
            ctrl.pause().stop().destroy()
        } finally {
            unsub()
        }
    }

    @Test
    @Config(application = Application::class)
    fun plainApplicationHandlesShareTokenIntentWithoutCrashing() {
        val ctrl =
            Robolectric.buildActivity(
                    ShareHostActivity::class.java,
                    shareTokenIntent("tok-no-crow-app"),
                )
                .setup()
        ctrl.newIntent(shareTokenIntent("tok-no-crow-app-2"))
        ctrl.pause().stop().destroy()
    }
}
