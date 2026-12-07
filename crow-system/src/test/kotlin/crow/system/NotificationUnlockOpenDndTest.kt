package crow.system

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/**
 * Raven R6d's notification core (`RAVEN-R6.md` §5, §9): actions that open the app, actions that
 * need an unlocked phone, and Do Not Disturb.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationUnlockOpenDndTest {

    private fun drain() {
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        flush()
        ShadowLooper.idleMainLooper()
        flush()
    }

    private fun approvalNotification(): Notification =
        Notification(
            id = "apr:a1",
            channel = "c",
            title = "Huginn wants to edit notes.md",
            text = "Review or deny",
            actions =
                listOf(
                    NotificationAction("Review", open = "raven://agent/primary/approval/a1"),
                    NotificationAction("Deny", handler = "deny", payload = "a1", requireUnlocked = true),
                    NotificationAction(
                        "Reply",
                        handler = "reply",
                        payload = "primary",
                        reply = ReplyInput("Message"),
                        requireUnlocked = true,
                    ),
                    NotificationAction("Snooze", handler = "snooze"),
                ),
        )

    private fun postApproval(app: AndroidNotificationsTest.TestNotifApp): android.app.Notification {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")
        assertTrue(notifications.post(approvalNotification()))
        val nm = app.getSystemService(NotificationManager::class.java)
        return nm.activeNotifications.single { it.tag == "apr:a1" }.notification
    }

    @Test
    fun anActionNeedsAHandlerOrAnOpenLinkNeverBoth() {
        assertFailsWith<IllegalArgumentException> { NotificationAction("Nothing") }
        assertFailsWith<IllegalArgumentException> {
            NotificationAction("Both", handler = "h", open = "app://x")
        }
        assertFailsWith<IllegalArgumentException> {
            NotificationAction("Reply", open = "app://x", reply = ReplyInput("r"))
        }
        assertFailsWith<IllegalArgumentException> { NotificationAction("Blank", open = " ") }
    }

    @Test
    @Config(application = AndroidNotificationsTest.TestNotifApp::class, sdk = [34])
    fun openActionsLaunchTheAppAndUnlockOnlyActionsAskAndroidForTheUnlock() {
        val app = RuntimeEnvironment.getApplication() as AndroidNotificationsTest.TestNotifApp
        // Only the handlers exist: an open action needs none, even in a debug build.
        app.processHost.notifications.onAction("deny") {}
        app.processHost.notifications.onAction("reply") {}
        app.processHost.notifications.onAction("snooze") {}
        val posted = postApproval(app)

        val review = shadowOf(posted.actions[0].actionIntent)
        assertTrue(review.isActivity, "Review opens the app, it doesn't go through the receiver")
        assertEquals("raven://agent/primary/approval/a1", review.savedIntent.dataString)
        assertEquals(Intent.ACTION_VIEW, review.savedIntent.action)
        assertTrue((review.flags and PendingIntent.FLAG_IMMUTABLE) != 0)

        assertFalse(posted.actions[0].isAuthenticationRequired)
        assertTrue(posted.actions[1].isAuthenticationRequired, "Deny asks to unlock on 12+")
        assertTrue(posted.actions[2].isAuthenticationRequired, "Reply asks to unlock on 12+")
        assertFalse(posted.actions[3].isAuthenticationRequired)
        // Android does the asking on 12+, so the receiver never has to refuse.
        val deny = shadowOf(posted.actions[1].actionIntent).savedIntent
        assertFalse(deny.hasExtra(CrowNotificationReceiver.EXTRA_REQUIRE_UNLOCKED))
    }

    @Test
    @Config(application = AndroidNotificationsTest.TestNotifApp::class, sdk = [30])
    fun android11RefusesUnlockOnlyActionsOnALockedPhoneWithAToast() {
        val app = RuntimeEnvironment.getApplication() as AndroidNotificationsTest.TestNotifApp
        val ran = ArrayList<String>()
        val notifications = app.processHost.notifications
        notifications.onAction("deny") { ran += "deny:${it.payload}" }
        notifications.onAction("reply") { ran += "reply" }
        notifications.onAction("snooze") { ran += "snooze" }
        val posted = postApproval(app)
        fun fire(index: Int) {
            CrowNotificationReceiver()
                .onReceive(app, shadowOf(posted.actions[index].actionIntent).savedIntent)
            drain()
        }

        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceLocked(true)
        fire(1)
        assertEquals(emptyList(), ran, "Deny must not run on a locked phone")
        assertEquals("Unlock to continue", ShadowToast.getTextOfLatestToast())
        fire(2)
        assertEquals(emptyList(), ran)
        assertEquals("Unlock to reply", ShadowToast.getTextOfLatestToast())
        fire(3)
        assertEquals(listOf("snooze"), ran, "an action that doesn't need the unlock still runs")

        keyguard.setIsDeviceLocked(false)
        fire(1)
        assertEquals(listOf("snooze", "deny:a1"), ran)
    }

    @Test
    @Config(application = AndroidNotificationsTest.TestNotifApp::class, sdk = [34])
    fun doNotDisturbFollowsTheInterruptionFilterLive() {
        val app = RuntimeEnvironment.getApplication() as AndroidNotificationsTest.TestNotifApp
        val nm = app.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        val notifications = app.processHost.notifications
        val seen = ArrayList<Boolean>()
        runWithOwner(app.processHost.owner) {
            effect({ notifications.isDoNotDisturb.value }) { v, _ -> seen += v }
        }
        flush()

        for (filter in
            listOf(
                NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                NotificationManager.INTERRUPTION_FILTER_ALL,
                NotificationManager.INTERRUPTION_FILTER_NONE,
            )) {
            nm.setInterruptionFilter(filter)
            app.sendBroadcast(Intent(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED))
            drain()
        }
        assertEquals(listOf(false, true, false, true), seen)
    }
}
