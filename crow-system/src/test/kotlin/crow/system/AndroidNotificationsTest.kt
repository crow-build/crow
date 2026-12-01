package crow.system

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification as AndroidNotification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Bundle
import crow.runtime.PermissionStatus
import crow.runtime.reportPermissionResult
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.CrowApplication
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidNotificationsTest {

    class TestNotifApp : CrowApplication()

    class ForegroundProbeActivity : Activity()

    @After
    fun tearDown() {
        CrowNotificationReceiver.actionTimeoutMillis =
            CrowNotificationReceiver.DEFAULT_ACTION_TIMEOUT_MILLIS
        SystemLog.sink = null
    }

    private fun grantPostNotifications(app: Application) {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun drainAsync(waitMs: Long = 100L) {
        ShadowLooper.idleMainLooper(waitMs, TimeUnit.MILLISECONDS)
        flush()
        ShadowLooper.idleMainLooper()
        flush()
    }

    private fun createPendingResult(): BroadcastReceiver.PendingResult =
        ReflectionHelpers.callStaticMethod(
            ShadowBroadcastPendingResult::class.java,
            "create",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(String::class.java, null),
            ReflectionHelpers.ClassParameter.from(Bundle::class.java, null),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )

    private fun invokeReceiverWithPendingResult(
        context: Context,
        intent: Intent,
    ): Boolean {
        val pending = createPendingResult()
        val receiver = CrowNotificationReceiver()
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)
        receiver.onReceive(context, intent)
        assertNull(
            ReflectionHelpers.getField<Any?>(receiver, "mPendingResult"),
            "CrowNotificationReceiver must call goAsync()",
        )
        drainAsync()
        return shadowOf(pending).future.isDone
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun manifestDeclaresPostNotificationsAndNonExportedCrowNotificationReceiver() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val pkgInfo =
            pm.getPackageInfo(
                app.packageName,
                PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS,
            )
        assertTrue(
            Manifest.permission.POST_NOTIFICATIONS in
                (pkgInfo.requestedPermissions ?: emptyArray()),
            "crow-system manifest must declare POST_NOTIFICATIONS",
        )
        val receiverInfo =
            pkgInfo.receivers?.firstOrNull {
                it.name == CrowNotificationReceiver::class.java.name
            }
        assertNotNull(receiverInfo, "crow-system manifest must declare CrowNotificationReceiver")
        assertFalse(
            receiverInfo.exported,
            "CrowNotificationReceiver must have android:exported=\"false\"",
        )
    }

    /**
     * Two notifications that open the same link keep their own tap intents. Sharing one would make
     * the second post overwrite the first's one-time token, so after one tap the other did nothing.
     */
    @Test
    @Config(application = TestNotifApp::class)
    fun notificationsWithTheSameLinkKeepTheirOwnTapTokens() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("messages", "Messages", Importance.Default)

        for (id in listOf("a", "b")) {
            assertTrue(
                notifications.post(
                    Notification(
                        id = id,
                        channel = "messages",
                        title = id,
                        text = "same link",
                        onTap = "crow://same",
                    )
                )
            )
        }
        val tokens =
            listOf("a", "b").map { id ->
                val tap =
                    assertNotNull(
                        nm.activeNotifications.single { it.tag == id }.notification.contentIntent
                    )
                shadowOf(tap)
                    .savedIntent
                    .getStringExtra(AndroidNotifications.EXTRA_NOTIFICATION_TAP_TOKEN)
            }
        assertEquals(
            2,
            tokens.filterNotNull().toSet().size,
            "each notification needs its own tap token: $tokens",
        )
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun channelsPostUpdateCancelIdsAndSmallIconResolutionWorkEndToEnd() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        app.applicationInfo.icon = android.R.drawable.ic_menu_compass
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications

        notifications.channel(
            "messages",
            "Messages",
            Importance.High,
            description = "Agent replies",
        )
        val ch = nm.getNotificationChannel("messages")
        assertNotNull(ch)
        assertEquals("Messages", ch.name.toString())
        assertEquals("Agent replies", ch.description)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ch.importance)
        assertTrue(notifications.channelEnabled("messages").peek())

        // Post uses string id as tag and fixed int id = 0.
        assertTrue(
            notifications.post(
                Notification(
                    id = "raven:primary",
                    channel = "messages",
                    title = "Huginn",
                    text = "Flight moved",
                    onlyAlertOnce = true,
                )
            )
        )
        val posted = nm.activeNotifications.single { it.tag == "raven:primary" }
        assertEquals(0, posted.id, "Notification int id must be fixed at 0")
        assertEquals(
            "Huginn",
            posted.notification.extras.getCharSequence(AndroidNotification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            "Flight moved",
            posted.notification.extras.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString(),
        )
        assertTrue((posted.notification.flags and AndroidNotification.FLAG_ONLY_ALERT_ONCE) != 0)
        // Default small icon falls back to launcher icon when ic_notification is absent.
        assertEquals(android.R.drawable.ic_menu_compass, posted.notification.smallIcon.resId)

        // Posting same string id updates in place and smallIcon override wins.
        assertTrue(
            notifications.post(
                Notification(
                    id = "raven:primary",
                    channel = "messages",
                    title = "Huginn",
                    text = "Updated body",
                    smallIcon = android.R.drawable.ic_dialog_email,
                )
            )
        )
        assertEquals(1, nm.activeNotifications.size)
        val updated = nm.activeNotifications.single()
        assertEquals(
            "Updated body",
            updated.notification.extras.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(android.R.drawable.ic_dialog_email, updated.notification.smallIcon.resId)

        // When ic_notification drawable exists, it wins over launcher icon while explicit override
        // still wins.
        val fakeResources =
            object :
                Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
                override fun getIdentifier(
                    name: String?,
                    defType: String?,
                    defPackage: String?,
                ): Int {
                    if (
                        name == "ic_notification" &&
                            defType == "drawable" &&
                            defPackage == app.packageName
                    ) {
                        return android.R.drawable.ic_popup_reminder
                    }
                    return super.getIdentifier(name, defType, defPackage)
                }
            }
        val wrappedCtx =
            object : ContextWrapper(app) {
                override fun getResources(): Resources = fakeResources
            }
        val customAndroid = AndroidNotifications(app.processHost, wrappedCtx)
        try {
            assertEquals(android.R.drawable.ic_popup_reminder, customAndroid.resolveSmallIcon(null))
            assertEquals(
                android.R.drawable.ic_dialog_alert,
                customAndroid.resolveSmallIcon(android.R.drawable.ic_dialog_alert),
            )
        } finally {
            customAndroid.close()
        }

        // Cancel removes (tag = id, int id = 0).
        notifications.cancel("raven:primary")
        assertTrue(nm.activeNotifications.isEmpty())

        // Delete channel removes it and flips channelEnabled to false.
        notifications.deleteChannel("messages")
        assertNull(nm.getNotificationChannel("messages"))
        assertFalse(notifications.channelEnabled("messages").peek())
    }

    @Test
    @Config(application = TestNotifApp::class, sdk = [34])
    fun stylesBuildBigTextProgressAndApi28PersonMessagingStyle() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        // BigText
        notifications.post(
            Notification(
                id = "big",
                channel = "c",
                title = "Summary",
                text = "Short",
                style = NotificationStyle.BigText("Much longer expanded body text"),
            )
        )
        val bigNotif = nm.activeNotifications.single { it.tag == "big" }.notification
        assertEquals(
            "Much longer expanded body text",
            bigNotif.extras.getCharSequence(AndroidNotification.EXTRA_BIG_TEXT)?.toString(),
        )

        // Progress (determinate & indeterminate)
        notifications.post(
            Notification(
                id = "prog",
                channel = "c",
                title = "Sync",
                text = "40%",
                style = NotificationStyle.Progress(current = 40, max = 100, indeterminate = false),
            )
        )
        val progNotif = nm.activeNotifications.single { it.tag == "prog" }.notification
        assertEquals(40, progNotif.extras.getInt(AndroidNotification.EXTRA_PROGRESS))
        assertEquals(100, progNotif.extras.getInt(AndroidNotification.EXTRA_PROGRESS_MAX))
        assertFalse(progNotif.extras.getBoolean(AndroidNotification.EXTRA_PROGRESS_INDETERMINATE))

        notifications.post(
            Notification(
                id = "prog-ind",
                channel = "c",
                title = "Sync",
                text = "Working",
                style = NotificationStyle.Progress(indeterminate = true),
            )
        )
        val progIndNotif = nm.activeNotifications.single { it.tag == "prog-ind" }.notification
        assertTrue(progIndNotif.extras.getBoolean(AndroidNotification.EXTRA_PROGRESS_INDETERMINATE))

        // Messaging on API 28+ uses android.app.Person.
        notifications.post(
            Notification(
                id = "chat",
                channel = "c",
                title = "Huginn",
                text = "Latest",
                style =
                    NotificationStyle.Messaging(
                        messages =
                            listOf(
                                NotificationStyle.Messaging.Message(
                                    sender = "Huginn",
                                    text = "Flight moved",
                                    time = 1_000L,
                                ),
                                NotificationStyle.Messaging.Message(
                                    sender = null,
                                    text = "Rebook please",
                                    time = 2_000L,
                                ),
                            )
                    ),
            )
        )
        val msgNotif = nm.activeNotifications.single { it.tag == "chat" }.notification
        val selfPerson =
            msgNotif.extras.getParcelable(
                AndroidNotification.EXTRA_MESSAGING_PERSON,
                Person::class.java,
            )
        assertNotNull(selfPerson, "API 28+ MessagingStyle must use android.app.Person")
        assertEquals("You", selfPerson.name?.toString())

        @Suppress("DEPRECATION")
        val rawMessages = msgNotif.extras.getParcelableArray(AndroidNotification.EXTRA_MESSAGES)
        assertNotNull(rawMessages)
        assertEquals(2, rawMessages.size)
        val firstBundle = rawMessages[0] as Bundle
        val secondBundle = rawMessages[1] as Bundle
        assertEquals("Flight moved", firstBundle.getCharSequence("text")?.toString())
        assertEquals(
            "Huginn",
            firstBundle.getParcelable("sender_person", Person::class.java)?.name?.toString(),
        )
        assertEquals("Rebook please", secondBundle.getCharSequence("text")?.toString())
        // Null sender maps to self Person (or null sender_person representing self).
        val secondSender = secondBundle.getParcelable("sender_person", Person::class.java)
        assertTrue(secondSender == null || secondSender.name?.toString() == "You")
    }

    @Test
    @Config(application = TestNotifApp::class, sdk = [27])
    fun messagingStyleUsesPlainTextFormOnApi26And27() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        assertTrue(
            notifications.post(
                Notification(
                    id = "chat27",
                    channel = "c",
                    title = "Huginn",
                    text = "Latest",
                    style =
                        NotificationStyle.Messaging(
                            messages =
                                listOf(
                                    NotificationStyle.Messaging.Message(
                                        sender = "Huginn",
                                        text = "Hello from 27",
                                        time = 1_000L,
                                    ),
                                    NotificationStyle.Messaging.Message(
                                        sender = null,
                                        text = "My reply",
                                        time = 2_000L,
                                    ),
                                )
                        ),
                )
            )
        )
        val msgNotif = nm.activeNotifications.single { it.tag == "chat27" }.notification
        assertEquals(
            "You",
            msgNotif.extras
                .getCharSequence(AndroidNotification.EXTRA_SELF_DISPLAY_NAME)
                ?.toString(),
        )
        @Suppress("DEPRECATION")
        val rawMessages = msgNotif.extras.getParcelableArray(AndroidNotification.EXTRA_MESSAGES)
        assertNotNull(rawMessages)
        assertEquals(2, rawMessages.size)
        val first = rawMessages[0] as Bundle
        val second = rawMessages[1] as Bundle
        assertEquals("Huginn", first.getCharSequence("sender")?.toString())
        assertEquals("Hello from 27", first.getCharSequence("text")?.toString())
        assertEquals("My reply", second.getCharSequence("text")?.toString())
        assertNull(second.getCharSequence("sender"))
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun actionPendingIntentsAreExplicitHaveUniqueDataUrisAndUseCorrectMutabilityFlags() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")
        notifications.onAction("rebook") {}
        notifications.onAction("reply") {}

        assertTrue(
            notifications.post(
                Notification(
                    id = "raven:primary",
                    channel = "c",
                    title = "Huginn",
                    text = "Rebook?",
                    actions =
                        listOf(
                            NotificationAction("Rebook", handler = "rebook", payload = "fl-1"),
                            NotificationAction(
                                "Reply",
                                handler = "reply",
                                payload = "primary",
                                reply = ReplyInput("Message"),
                            ),
                        ),
                )
            )
        )

        val posted = nm.activeNotifications.single { it.tag == "raven:primary" }.notification
        assertEquals(2, posted.actions.size)

        val plainAction = posted.actions[0]
        val plainShadow = shadowOf(plainAction.actionIntent)
        assertEquals(
            ComponentName(app, CrowNotificationReceiver::class.java),
            plainShadow.savedIntent.component,
            "Action intent must be explicit to CrowNotificationReceiver",
        )
        assertEquals(
            AndroidNotifications.buildActionUri("raven:primary", 0),
            plainShadow.savedIntent.data,
        )
        assertTrue(
            (plainShadow.flags and PendingIntent.FLAG_IMMUTABLE) != 0,
            "Plain action PendingIntent must use FLAG_IMMUTABLE",
        )
        assertEquals(
            0,
            plainShadow.flags and PendingIntent.FLAG_MUTABLE,
            "Plain action PendingIntent must NOT use FLAG_MUTABLE",
        )
        assertTrue(plainAction.remoteInputs.isNullOrEmpty())

        val replyAction = posted.actions[1]
        val replyShadow = shadowOf(replyAction.actionIntent)
        assertEquals(
            ComponentName(app, CrowNotificationReceiver::class.java),
            replyShadow.savedIntent.component,
            "Reply action intent must be explicit (required for FLAG_MUTABLE on Android 14+)",
        )
        assertEquals(
            AndroidNotifications.buildActionUri("raven:primary", 1),
            replyShadow.savedIntent.data,
        )
        assertNotEquals(plainShadow.savedIntent.data, replyShadow.savedIntent.data)
        assertTrue(
            (replyShadow.flags and PendingIntent.FLAG_MUTABLE) != 0,
            "Reply action PendingIntent must use FLAG_MUTABLE on API 31+",
        )
        assertEquals(
            0,
            replyShadow.flags and PendingIntent.FLAG_IMMUTABLE,
            "Reply action PendingIntent must NOT use FLAG_IMMUTABLE",
        )
        assertEquals(1, replyAction.remoteInputs?.size)
        assertEquals("Message", replyAction.remoteInputs[0].label?.toString())
        assertEquals(
            CrowNotificationReceiver.REMOTE_INPUT_KEY,
            replyAction.remoteInputs[0].resultKey,
        )
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun receiverRunsActionWithGoAsyncFinishesInFinallyHandlesErrorsTimeoutsAndOrphans() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        val received = ArrayList<ActionEvent>()
        val loggedWarnings = ArrayList<String>()
        val loggedErrors = ArrayList<String>()
        SystemLog.sink = { level, _, msg, _ ->
            when (level) {
                "W" -> loggedWarnings += msg
                "E" -> loggedErrors += msg
            }
        }

        notifications.onAction("ok") { received += it }
        notifications.onAction("boom") { throw IllegalStateException("handler exploded") }
        val timeoutCancelled = AtomicBoolean(false)
        notifications.onAction("slow") {
            try {
                delay(5_000L)
            } finally {
                timeoutCancelled.set(true)
            }
        }

        notifications.post(
            Notification(
                id = "n1",
                channel = "c",
                title = "Actions",
                text = "Tap",
                actions =
                    listOf(
                        NotificationAction("Ok", handler = "ok", payload = "p-ok"),
                        NotificationAction("Boom", handler = "boom", payload = "p-boom"),
                        NotificationAction("Slow", handler = "slow", payload = "p-slow"),
                    ),
            )
        )
        val posted = nm.activeNotifications.single { it.tag == "n1" }.notification

        // 1. Happy path.
        val okIntent = shadowOf(posted.actions[0].actionIntent).savedIntent
        assertTrue(invokeReceiverWithPendingResult(app, okIntent))
        assertEquals(listOf(ActionEvent("n1", "ok", "p-ok", null)), received)

        // 2. Failing handler is logged and still calls PendingResult.finish().
        val boomIntent = shadowOf(posted.actions[1].actionIntent).savedIntent
        assertTrue(invokeReceiverWithPendingResult(app, boomIntent))
        assertTrue(
            loggedErrors.any { "boom" in it },
            "Expected error log for failing handler: $loggedErrors",
        )

        // 3. Timed-out handler cancels at timeout budget, logs warning, and calls finish().
        CrowNotificationReceiver.actionTimeoutMillis = 50L
        val slowIntent = shadowOf(posted.actions[2].actionIntent).savedIntent
        val realPending = createPendingResult()
        val latch = CountDownLatch(1)
        val receiver = CrowNotificationReceiver()
        ReflectionHelpers.setField(receiver, "mPendingResult", realPending)
        receiver.onReceive(app, slowIntent)
        assertNull(
            ReflectionHelpers.getField<Any?>(receiver, "mPendingResult"),
            "CrowNotificationReceiver must call goAsync()",
        )
        val deadline = System.currentTimeMillis() + 2_000L
        while (!shadowOf(realPending).future.isDone && System.currentTimeMillis() < deadline) {
            drainAsync(20L)
            Thread.sleep(15L)
        }
        if (shadowOf(realPending).future.isDone) latch.countDown()
        assertTrue(
            latch.await(1, TimeUnit.SECONDS),
            "PendingResult.finish() must run after timeout",
        )
        assertTrue(timeoutCancelled.get(), "Timed-out handler coroutine must be cancelled")
        assertTrue(
            loggedWarnings.any { "timed out" in it },
            "Expected timeout warning: $loggedWarnings",
        )

        // 4. Orphaned handler name logs warning and finishes cleanly without crashing.
        val orphanIntent =
            Intent(app, CrowNotificationReceiver::class.java).apply {
                action = CrowNotificationReceiver.ACTION_NOTIFICATION_ACTION
                putExtra(CrowNotificationReceiver.EXTRA_NOTIFICATION_ID, "n1")
                putExtra(CrowNotificationReceiver.EXTRA_HANDLER_NAME, "old-removed-handler")
                putExtra(CrowNotificationReceiver.EXTRA_PAYLOAD, "")
            }
        assertTrue(invokeReceiverWithPendingResult(app, orphanIntent))
        assertTrue(
            loggedWarnings.any { "old-removed-handler" in it },
            "Expected orphan warning: $loggedWarnings",
        )
    }

    @Test
    @Config(application = Application::class)
    fun receiverLogsClearErrorWhenApplicationIsNotCrowApplication() {
        val app = RuntimeEnvironment.getApplication()
        val errors = ArrayList<String>()
        SystemLog.sink = { level, _, msg, _ -> if (level == "E") errors += msg }

        val intent =
            Intent(app, CrowNotificationReceiver::class.java).apply {
                action = CrowNotificationReceiver.ACTION_NOTIFICATION_ACTION
                putExtra(CrowNotificationReceiver.EXTRA_NOTIFICATION_ID, "n1")
                putExtra(CrowNotificationReceiver.EXTRA_HANDLER_NAME, "reply")
                putExtra(CrowNotificationReceiver.EXTRA_PAYLOAD, "")
            }
        CrowNotificationReceiver().onReceive(app, intent)
        assertTrue(
            errors.any { "CrowApplication" in it },
            "Expected clear CrowApplication error: $errors",
        )
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun inlineReplyClearsSpinnerAfterProcessDeathWithZeroInMemoryState() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)

        // Process 1: post a non-messaging notification with an inline reply action.
        val proc1Notifications = app.processHost.notifications
        proc1Notifications.channel("c", "C")
        proc1Notifications.onAction("reply") {}
        assertTrue(
            proc1Notifications.post(
                Notification(
                    id = "ticket:9",
                    channel = "c",
                    title = "Support",
                    text = "Need confirmation",
                    onlyAlertOnce = false,
                    actions =
                        listOf(
                            NotificationAction(
                                "Reply",
                                handler = "reply",
                                payload = "t-9",
                                reply = ReplyInput("Type reply"),
                            )
                        ),
                )
            )
        )
        val postedBeforeDeath = nm.activeNotifications.single { it.tag == "ticket:9" }.notification
        assertEquals(0, postedBeforeDeath.flags and AndroidNotification.FLAG_ONLY_ALERT_ONCE)
        val replyActionIntent = shadowOf(postedBeforeDeath.actions[0].actionIntent).savedIntent

        // Simulate process death: dispose old AndroidNotifications and install a brand-new instance
        // with ZERO in-memory state from posting; only OS activeNotifications remain!
        (proc1Notifications as AutoCloseable).close()
        val freshApp = TestNotifApp()
        val attachMethod =
            android.content.ContextWrapper::class
                .java
                .getDeclaredMethod("attachBaseContext", Context::class.java)
        attachMethod.isAccessible = true
        attachMethod.invoke(freshApp, app.baseContext)
        freshApp.onCreate()

        val receivedInProc2 = ArrayList<ActionEvent>()
        freshApp.processHost.notifications.onAction("reply") { event ->
            // Handler intentionally does NOT post or cancel ticket:9 -> receiver must recover &
            // clear spinner.
            receivedInProc2 += event
        }

        // Attach RemoteInput results just like Android SystemUI does on inline reply submission.
        val deliveredIntent1 = Intent(replyActionIntent)
        val inputBundle1 =
            Bundle().apply {
                putCharSequence(CrowNotificationReceiver.REMOTE_INPUT_KEY, "Confirmed!")
            }
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY).build()),
            deliveredIntent1,
            inputBundle1,
        )

        assertTrue(invokeReceiverWithPendingResult(freshApp, deliveredIntent1))
        assertEquals(
            listOf(ActionEvent("ticket:9", "reply", "t-9", "Confirmed!")),
            receivedInProc2,
        )

        // Verify active notification was recovered and re-posted with onlyAlertOnce and
        // remote-input history.
        val recovered1 = nm.activeNotifications.single { it.tag == "ticket:9" }.notification
        assertTrue(
            (recovered1.flags and AndroidNotification.FLAG_ONLY_ALERT_ONCE) != 0,
            "Spinner-clearing re-post must set FLAG_ONLY_ALERT_ONCE",
        )
        val history1 =
            recovered1.extras
                .getCharSequenceArray(AndroidNotification.EXTRA_REMOTE_INPUT_HISTORY)
                ?.map { it.toString() }
        assertEquals(listOf("Confirmed!"), history1)

        // Second reply prepends newest first.
        val deliveredIntent2 = Intent(replyActionIntent)
        val inputBundle2 =
            Bundle().apply {
                putCharSequence(CrowNotificationReceiver.REMOTE_INPUT_KEY, "Thanks again")
            }
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY).build()),
            deliveredIntent2,
            inputBundle2,
        )
        assertTrue(invokeReceiverWithPendingResult(freshApp, deliveredIntent2))
        val recovered2 = nm.activeNotifications.single { it.tag == "ticket:9" }.notification
        val history2 =
            recovered2.extras
                .getCharSequenceArray(AndroidNotification.EXTRA_REMOTE_INPUT_HISTORY)
                ?.map { it.toString() }
        assertEquals(listOf("Thanks again", "Confirmed!"), history2)
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun inlineReplyRespectsHandlerPostCancelAndSkipsHistoryForMessagingStyle() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        notifications.onAction("reply-msg-noop") {}
        notifications.onAction("reply-post") { ev ->
            notifications.post(
                Notification(
                    id = ev.notificationId,
                    channel = "c",
                    title = "Updated by handler",
                    text = "Got: ${ev.replyText}",
                )
            )
        }
        notifications.onAction("reply-cancel") { ev ->
            notifications.cancel(ev.notificationId)
        }

        // 1. Messaging style with no-op handler clears spinner with onlyAlertOnce, NO remote-input
        // history.
        notifications.post(
            Notification(
                id = "m1",
                channel = "c",
                title = "Huginn",
                text = "Ping",
                style =
                    NotificationStyle.Messaging(
                        listOf(NotificationStyle.Messaging.Message("Huginn", "Ping", 10L))
                    ),
                actions =
                    listOf(
                        NotificationAction(
                            "Reply",
                            handler = "reply-msg-noop",
                            reply = ReplyInput("Reply"),
                        )
                    ),
            )
        )
        val m1Intent =
            Intent(
                shadowOf(
                        nm.activeNotifications
                            .single { it.tag == "m1" }
                            .notification
                            .actions[0]
                            .actionIntent
                    )
                    .savedIntent
            )
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY).build()),
            m1Intent,
            Bundle().apply { putCharSequence(CrowNotificationReceiver.REMOTE_INPUT_KEY, "Pong") },
        )
        assertTrue(invokeReceiverWithPendingResult(app, m1Intent))
        val m1After = nm.activeNotifications.single { it.tag == "m1" }.notification
        assertTrue((m1After.flags and AndroidNotification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertNull(
            m1After.extras.getCharSequenceArray(AndroidNotification.EXTRA_REMOTE_INPUT_HISTORY),
            "Messaging style must not set EXTRA_REMOTE_INPUT_HISTORY on automatic spinner clear",
        )

        // 2. Handler posts an update -> receiver must not overwrite it.
        notifications.post(
            Notification(
                id = "m2",
                channel = "c",
                title = "Initial",
                text = "Old",
                actions =
                    listOf(
                        NotificationAction(
                            "Reply",
                            handler = "reply-post",
                            reply = ReplyInput("Reply"),
                        )
                    ),
            )
        )
        val m2Intent =
            Intent(
                shadowOf(
                        nm.activeNotifications
                            .single { it.tag == "m2" }
                            .notification
                            .actions[0]
                            .actionIntent
                    )
                    .savedIntent
            )
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY).build()),
            m2Intent,
            Bundle().apply { putCharSequence(CrowNotificationReceiver.REMOTE_INPUT_KEY, "Custom") },
        )
        assertTrue(invokeReceiverWithPendingResult(app, m2Intent))
        val m2After = nm.activeNotifications.single { it.tag == "m2" }.notification
        assertEquals(
            "Updated by handler",
            m2After.extras.getCharSequence(AndroidNotification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            "Got: Custom",
            m2After.extras.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString(),
        )
        assertNull(
            m2After.extras.getCharSequenceArray(AndroidNotification.EXTRA_REMOTE_INPUT_HISTORY)
        )

        // 3. Handler cancels notification -> receiver must not resurrect it.
        notifications.post(
            Notification(
                id = "m3",
                channel = "c",
                title = "Cancel me",
                text = "Bye",
                actions =
                    listOf(
                        NotificationAction(
                            "Reply",
                            handler = "reply-cancel",
                            reply = ReplyInput("Reply"),
                        )
                    ),
            )
        )
        val m3Intent =
            Intent(
                shadowOf(
                        nm.activeNotifications
                            .single { it.tag == "m3" }
                            .notification
                            .actions[0]
                            .actionIntent
                    )
                    .savedIntent
            )
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY).build()),
            m3Intent,
            Bundle().apply { putCharSequence(CrowNotificationReceiver.REMOTE_INPUT_KEY, "Gone") },
        )
        assertTrue(invokeReceiverWithPendingResult(app, m3Intent))
        assertNull(nm.activeNotifications.firstOrNull { it.tag == "m3" })
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun tapPendingIntentHasSingleTopClearTopUniqueTokenAndDeliversThroughCrowActivityAfterSavedState() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        assertTrue(
            notifications.post(
                Notification(
                    id = "tap:1",
                    channel = "c",
                    title = "Open",
                    text = "Tap to open",
                    onTap = "raven://agent/primary",
                )
            )
        )
        val n1 = nm.activeNotifications.single { it.tag == "tap:1" }.notification
        assertTrue((n1.flags and AndroidNotification.FLAG_AUTO_CANCEL) != 0)
        val tapShadow1 = shadowOf(n1.contentIntent)
        assertTrue(tapShadow1.isActivity)
        assertTrue((tapShadow1.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        val tapIntent1 = tapShadow1.savedIntent
        assertEquals("raven://agent/primary", tapIntent1.dataString)
        val expectedFlags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(expectedFlags, tapIntent1.flags and expectedFlags)
        val token1 = tapIntent1.getStringExtra(AndroidNotifications.EXTRA_NOTIFICATION_TAP_TOKEN)
        assertFalse(token1.isNullOrBlank(), "Tap intent must carry a one-time token")

        // Re-posting generates a fresh one-time token.
        notifications.post(
            Notification(
                id = "tap:1",
                channel = "c",
                title = "Open again",
                text = "Tap to open",
                onTap = "raven://agent/primary",
            )
        )
        val token2 =
            shadowOf(nm.activeNotifications.single { it.tag == "tap:1" }.notification.contentIntent)
                .savedIntent
                .getStringExtra(AndroidNotifications.EXTRA_NOTIFICATION_TAP_TOKEN)
        assertFalse(token2.isNullOrBlank())
        assertNotEquals(token1, token2, "Each post must mint a fresh one-time tap token")
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun enabledStateRefreshesOnBlockStateBroadcastsForegroundAndPermissionsAndBlocksPosting() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        val nm = app.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        val warnings = ArrayList<String>()
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }

        val enabledHistory = ArrayList<Boolean>()
        val channelHistory = ArrayList<Boolean>()
        runWithOwner(app.processHost.owner) {
            effect({ notifications.enabled.value }) { v, _ -> enabledHistory += v }
            effect({ notifications.channelEnabled("c").value }) { v, _ -> channelHistory += v }
        }
        flush()

        // Initially POST_NOTIFICATIONS is NOT granted on API 34 -> disabled.
        assertEquals(listOf(false), enabledHistory)
        assertEquals(listOf(false), channelHistory)
        assertFalse(
            notifications.post(
                Notification(id = "n0", channel = "c", title = "No", text = "Denied")
            )
        )
        assertTrue(nm.activeNotifications.isEmpty())
        assertEquals(1, warnings.size)

        // Granting POST_NOTIFICATIONS + reporting permission result refreshes enabled immediately.
        grantPostNotifications(app)
        app.processHost.reportPermissionResult(
            mapOf(Manifest.permission.POST_NOTIFICATIONS to PermissionStatus.Granted)
        )
        flush()
        assertEquals(listOf(false, true), enabledHistory)
        assertEquals(listOf(false, true), channelHistory)

        // App block-state broadcast (API 28+) refreshes enabled & channelEnabled.
        shadowNm.setNotificationsEnabled(false)
        app.sendBroadcast(Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED))
        drainAsync()
        assertEquals(listOf(false, true, false), enabledHistory)
        assertEquals(listOf(false, true, false), channelHistory)
        assertFalse(
            notifications.post(
                Notification(id = "n1", channel = "c", title = "Blocked", text = "App off")
            )
        )
        assertTrue(nm.activeNotifications.isEmpty())

        // Re-enable in settings without broadcast, then return to foreground -> refreshes via
        // isForeground!
        shadowNm.setNotificationsEnabled(true)
        assertFalse(notifications.enabled.peek(), "Should not yet know until foreground return")
        val actCtrl = Robolectric.buildActivity(ForegroundProbeActivity::class.java).setup()
        drainAsync()
        assertEquals(listOf(false, true, false, true), enabledHistory)
        assertEquals(listOf(false, true, false, true), channelHistory)

        // Channel block-state broadcast refreshes channelEnabled and blocks post to that channel.
        nm.getNotificationChannel("c").importance = NotificationManager.IMPORTANCE_NONE
        app.sendBroadcast(
            Intent(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                .putExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID, "c")
        )
        drainAsync()
        assertEquals(listOf(false, true, false, true, false), channelHistory)
        assertFalse(
            notifications.post(
                Notification(id = "n2", channel = "c", title = "Blocked", text = "Ch off")
            )
        )
        assertTrue(nm.activeNotifications.isEmpty())
        assertTrue(warnings.size >= 3)

        actCtrl.pause().stop().destroy()
    }

    @Test
    @Config(application = TestNotifApp::class)
    fun debugBuildChecksRegisteredActionHandlersAtPostCallSite() {
        val app = RuntimeEnvironment.getApplication() as TestNotifApp
        grantPostNotifications(app)
        val notifications = app.processHost.notifications
        notifications.channel("c", "C")

        val notif =
            Notification(
                id = "dbg",
                channel = "c",
                title = "Check",
                text = "Typo",
                actions = listOf(NotificationAction("Go", handler = "typo-handler")),
            )

        // Debuggable build throws at post().
        app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        assertFailsWith<IllegalStateException> { notifications.post(notif) }

        // Release build does not throw at post().
        app.applicationInfo.flags =
            app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        assertTrue(notifications.post(notif))
    }
}
