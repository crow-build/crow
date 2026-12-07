package crow.system

import android.app.Notification as AndroidNotification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Bundle
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import crow.ui.node.CrowApplication
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = CrowApplication::class)
class NotificationListenerAndroidTest {

    @Test
    fun sdk35GrantDetectionUsesNotificationManagerAndRefreshesOnForeground() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val component = NotificationListenerAllowedSource.listenerComponent(app.packageName)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val special = process.permissions.special(SpecialAccess.NotificationListener)
            val connected = process.notificationListener.connected
            assertSame(special, connected)
            assertFalse(special.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ special.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            // Grant in Settings while backgrounded -> updates on foreground return.
            ctrl.pause().stop()
            assertFalse(process.isForeground.peek())
            shadowOf(nm).setNotificationListenerAccessGranted(component, true)
            ctrl.restart().resume()
            assertTrue(process.isForeground.peek())
            assertTrue(special.peek())
            assertTrue(connected.peek())
            assertEquals(listOf(false, true), log)

            // Revoke in Settings while backgrounded -> updates on foreground return.
            ctrl.pause().stop()
            shadowOf(nm).setNotificationListenerAccessGranted(component, false)
            ctrl.restart().resume()
            assertFalse(special.peek())
            assertFalse(connected.peek())
            assertEquals(listOf(false, true, false), log)

            // openSettings opens ACTION_NOTIFICATION_LISTENER_SETTINGS.
            assertTrue(process.permissions.openSettings(SpecialAccess.NotificationListener))
            val started = shadowOf(ctrl.get()).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, started.action)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [26])
    fun sdk26GrantDetectionReadsSecureSettingsEnabledNotificationListeners() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val component = NotificationListenerAllowedSource.listenerComponent(app.packageName)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val special = process.permissions.special(SpecialAccess.NotificationListener)
            val connected = process.notificationListener.connected
            assertSame(special, connected)
            assertFalse(special.peek())

            // Other apps' listeners must NOT match.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                NotificationListenerAllowedSource.ENABLED_NOTIFICATION_LISTENERS,
                "com.other.app/com.other.app.OtherListener:com.third/com.third.Svc",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())

            // Another listener class in our own package is not ours either.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                NotificationListenerAllowedSource.ENABLED_NOTIFICATION_LISTENERS,
                "${app.packageName}/${app.packageName}.SomeOtherListener",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())

            // Adding our component in colon-separated list grants access on foreground return.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                NotificationListenerAllowedSource.ENABLED_NOTIFICATION_LISTENERS,
                "com.other.app/com.other.app.OtherListener:${component.flattenToString()}",
            )
            ctrl.restart().resume()
            assertTrue(special.peek())
            assertTrue(connected.peek())

            // Clearing the setting revokes access on foreground return.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                NotificationListenerAllowedSource.ENABLED_NOTIFICATION_LISTENERS,
                "",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())

            // openSettings also opens ACTION_NOTIFICATION_LISTENER_SETTINGS on API 26.
            assertTrue(process.permissions.openSettings(SpecialAccess.NotificationListener))
            val started = shadowOf(ctrl.get()).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, started.action)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun visibilitySecretNotificationsAreAlwaysSkippedEvenWhenUnlocked() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val listener = process.notificationListener
        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()

        val posted = ArrayList<PostedNotification>()
        val removed = ArrayList<String>()
        val unsubPost = listener.onPosted { posted += it }
        val unsubRemove = listener.onRemoved { removed += it }
        try {
            service.onListenerConnected()
            assertTrue(listener.connected.peek())

            // 1. Fresh VISIBILITY_SECRET notification is ignored completely (never cached, never
            // emitted on post or remove).
            val secretSbn =
                buildSbn(
                    packageName = "com.bank.app",
                    id = 1,
                    title = "Secret",
                    text = "Balance 1234",
                    visibility = AndroidNotification.VISIBILITY_SECRET,
                )
            service.onNotificationPosted(secretSbn)
            assertTrue(listener.active().isEmpty())
            assertTrue(posted.isEmpty())

            service.onNotificationRemoved(secretSbn)
            assertTrue(removed.isEmpty())

            // 2. VISIBILITY_PRIVATE and VISIBILITY_PUBLIC are delivered normally.
            val privateSbn =
                buildSbn(
                    packageName = "com.chat.app",
                    id = 2,
                    title = "Alice",
                    text = "Hey there",
                    visibility = AndroidNotification.VISIBILITY_PRIVATE,
                )
            service.onNotificationPosted(privateSbn)
            assertEquals(1, listener.active().size)
            assertEquals(1, posted.size)
            assertEquals("Hey there", posted.single().text)

            // 3. Updating an active notification in place to VISIBILITY_SECRET evicts it and emits
            // onRemoved so stale content and reply actions cannot survive.
            val upgradedSecretSbn =
                buildSbn(
                    packageName = "com.chat.app",
                    id = 2,
                    title = "Alice",
                    text = "Now secret",
                    visibility = AndroidNotification.VISIBILITY_SECRET,
                )
            service.onNotificationPosted(upgradedSecretSbn)
            assertTrue(listener.active().isEmpty())
            assertEquals(1, posted.size)
            assertEquals(listOf(privateSbn.key), removed)
            assertEquals(
                NotificationReplyResult.NotActive,
                listener.reply(privateSbn.key, "should not send"),
            )
        } finally {
            unsubPost()
            unsubRemove()
            service.onListenerDisconnected()
        }
    }

    @Test
    fun onListenerConnectedSeedsExistingNonSecretActiveNotificationsAndSkipsSecretOnes() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val listener = process.notificationListener
        val visibleSbn =
            buildSbn(
                packageName = "com.chat.app",
                id = 100,
                title = "Bob",
                text = "Already waiting",
                visibility = AndroidNotification.VISIBILITY_PRIVATE,
            )
        val secretSbn =
            buildSbn(
                packageName = "com.bank.app",
                id = 101,
                title = "Secret",
                text = "Do not read",
                visibility = AndroidNotification.VISIBILITY_SECRET,
            )
        val service =
            Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()
        service.activeNotificationsProvider = { arrayOf(visibleSbn, secretSbn) }
        try {
            service.onListenerConnected()
            val active = listener.active()
            assertEquals(1, active.size)
            assertEquals(visibleSbn.key, active.single().key)
            assertEquals("Already waiting", active.single().text)
        } finally {
            service.onListenerDisconnected()
        }
    }

    @Test
    fun rebindReplacesStaleEntriesAndALateDisconnectFromTheOldInstanceIsIgnored() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val listener = app.processHost.notificationListener
        val first = buildSbn(packageName = "com.chat.app", id = 1, title = "Old", text = "Gone now")
        val second = buildSbn(packageName = "com.chat.app", id = 2, title = "New", text = "Still here")
        val oldService =
            Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()
        val newService =
            Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()
        oldService.activeNotificationsProvider = { arrayOf(first) }
        newService.activeNotificationsProvider = { arrayOf(second) }
        try {
            oldService.onListenerConnected()
            assertEquals(listOf(first.key), listener.active().map { it.key })

            // Android rebinds: the new instance seeds from the shade, dropping what was dismissed.
            newService.onListenerConnected()
            assertEquals(listOf(second.key), listener.active().map { it.key })

            // The old instance's disconnect arrives late and must not wipe the live connection.
            oldService.onListenerDisconnected()
            assertEquals(listOf(second.key), listener.active().map { it.key })
        } finally {
            newService.onListenerDisconnected()
        }
    }

    @Test
    fun appLabelFromPackageManagerAndFallbackAreCappedAt50Characters() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val listener = process.notificationListener
        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()

        // Install a package with an 80-character developer-controlled label.
        val longLabelPkg = "com.example.longlabel"
        val eightyCharLabel = "X".repeat(80)
        installPackage(app, longLabelPkg, eightyCharLabel)

        val unknownLongPkg = "com.example." + "z".repeat(70)
        try {
            service.onListenerConnected()
            service.onNotificationPosted(
                buildSbn(
                    packageName = longLabelPkg,
                    id = 10,
                    title = "Hello",
                    text = "Body",
                )
            )
            service.onNotificationPosted(
                buildSbn(
                    packageName = unknownLongPkg,
                    id = 11,
                    title = "Fallback",
                    text = "Body 2",
                )
            )

            val byPkg = listener.active().associateBy { it.packageName }
            assertEquals(
                PostedNotification.MAX_APP_LABEL_LENGTH,
                byPkg.getValue(longLabelPkg).appLabel.length,
            )
            assertEquals("X".repeat(50), byPkg.getValue(longLabelPkg).appLabel)

            assertEquals(
                PostedNotification.MAX_APP_LABEL_LENGTH,
                byPkg.getValue(unknownLongPkg).appLabel.length,
            )
            assertEquals(unknownLongPkg.take(50), byPkg.getValue(unknownLongPkg).appLabel)
        } finally {
            service.onListenerDisconnected()
        }
    }

    @Test
    fun sdk35ExtractsConversationTitleBigTextMessagesAndDispatchesRemoteInputReply() = runBlocking {
        verifyExtractionAndRemoteInputReply(sdk35 = true)
    }

    @Test
    @Config(sdk = [26])
    fun sdk26ExtractsMessagesAndDispatchesRemoteInputReply() = runBlocking {
        verifyExtractionAndRemoteInputReply(sdk35 = false)
    }

    private suspend fun verifyExtractionAndRemoteInputReply(sdk35: Boolean) {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val listener = process.notificationListener
        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()

        val replyActionName = "crow.system.test.ACTION_INLINE_REPLY"
        val replyResultKey = "crow_test_reply_text"
        var receivedReplyText: String? = null
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val bundle = intent?.let { RemoteInput.getResultsFromIntent(it) }
                    receivedReplyText = bundle?.getCharSequence(replyResultKey)?.toString()
                }
            }
        val filter = IntentFilter(replyActionName)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter)
        }

        installPackage(app, "com.msg.app", "ChatApp")
        try {
            service.onListenerConnected()

            val replyIntent = Intent(replyActionName).setPackage(app.packageName)
            val flags =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
            val pendingIntent = PendingIntent.getBroadcast(app, 7, replyIntent, flags)
            val remoteInput =
                RemoteInput.Builder(replyResultKey)
                    .setLabel("Reply")
                    .setAllowFreeFormInput(true)
                    .build()
            val replyAction =
                AndroidNotification.Action.Builder(null, "Reply", pendingIntent)
                    .addRemoteInput(remoteInput)
                    .build()

            val messageBundles =
                (1..7).map { i ->
                    Bundle().apply {
                        putCharSequence("text", "Line $i")
                        putLong("time", 1000L * i)
                        if (sdk35) {
                            putParcelable(
                                "sender_person",
                                Person.Builder().setName("Sender $i").build(),
                            )
                        } else {
                            putCharSequence("sender", "Sender $i")
                        }
                    }
                }
            val extras =
                Bundle().apply {
                    putCharSequence(AndroidNotification.EXTRA_CONVERSATION_TITLE, "Team Room")
                    putCharSequence(AndroidNotification.EXTRA_TITLE, "Fallback Title")
                    putCharSequence(AndroidNotification.EXTRA_BIG_TEXT, "Expanded big text body")
                    putCharSequence(AndroidNotification.EXTRA_TEXT, "Short body")
                    putParcelableArray(
                        AndroidNotification.EXTRA_MESSAGES,
                        messageBundles.toTypedArray(),
                    )
                }

            val sbn =
                buildSbn(
                    packageName = "com.msg.app",
                    id = 42,
                    postTime = 1_700_000_123_000L,
                    category = AndroidNotification.CATEGORY_MESSAGE,
                    extras = extras,
                    actions = arrayOf(replyAction),
                )
            service.onNotificationPosted(sbn)

            val active = listener.active().single()
            assertEquals("com.msg.app", active.packageName)
            assertEquals("ChatApp", active.appLabel)
            assertEquals(1_700_000_123_000L, active.postedAtMillis)
            assertEquals(AndroidNotification.CATEGORY_MESSAGE, active.category)
            assertEquals("Team Room", active.title)
            assertEquals("Expanded big text body", active.text)
            assertTrue(active.canReply)
            assertFalse(active.isOngoing)
            // Capped to last 5 messages (lines 3..7).
            assertEquals(5, active.messages.size)
            assertEquals(
                NotificationMessageLine("Sender 3", "Line 3", 3000L),
                active.messages.first(),
            )
            assertEquals(
                NotificationMessageLine("Sender 7", "Line 7", 7000L),
                active.messages.last(),
            )

            // Blank text throws IllegalArgumentException.
            assertFailsWith<IllegalArgumentException> { listener.reply(active.key, "  ") }

            // Real RemoteInput reply dispatch reaches our BroadcastReceiver with the reply text.
            val result = listener.reply(active.key, "On my way!")
            assertEquals(NotificationReplyResult.Sent, result)
            shadowOf(app.mainLooper).idle()
            assertEquals("On my way!", receivedReplyText)

            // Notification without free-form RemoteInput -> canReply=false, NoReplyAction.
            val noFreeFormInput =
                RemoteInput.Builder("choice_only")
                    .setAllowFreeFormInput(false)
                    .setChoices(arrayOf("Yes", "No"))
                    .build()
            val choiceAction =
                AndroidNotification.Action.Builder(null, "Choose", pendingIntent)
                    .addRemoteInput(noFreeFormInput)
                    .build()
            val noReplySbn =
                buildSbn(
                    packageName = "com.msg.app",
                    id = 43,
                    title = "Alert",
                    text = "No text reply",
                    actions = arrayOf(choiceAction),
                    flags = AndroidNotification.FLAG_ONGOING_EVENT,
                )
            service.onNotificationPosted(noReplySbn)
            val ongoingEntry = listener.active().first { it.key == noReplySbn.key }
            assertFalse(ongoingEntry.canReply)
            assertTrue(ongoingEntry.isOngoing)
            assertEquals(
                NotificationReplyResult.NoReplyAction,
                listener.reply(noReplySbn.key, "hello"),
            )

            // Cancelling the PendingIntent makes reply return NotActive and evicts the entry.
            pendingIntent.cancel()
            assertEquals(
                NotificationReplyResult.NotActive,
                listener.reply(active.key, "too late"),
            )
            assertTrue(listener.active().none { it.key == active.key })

            // Removing an active notification clears it and returns NotActive on reply.
            service.onNotificationRemoved(noReplySbn)
            assertTrue(listener.active().isEmpty())
            assertEquals(
                NotificationReplyResult.NotActive,
                listener.reply(noReplySbn.key, "after remove"),
            )
        } finally {
            try {
                app.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {}
            service.onListenerDisconnected()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disconnectClearsActiveAndDisposingOwnerLeavesZeroSubscribers() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val listener = process.notificationListener
        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()

        runWithOwner(process.owner) {
            effect({ listener.connected.value }) { _, _ -> }
        }
        flush()
        assertTrue(subscriberCount(listener.connected) > 0)

        service.onListenerConnected()
        assertTrue(listener.connected.peek())
        service.onNotificationPosted(
            buildSbn(packageName = "com.example.a", id = 1, title = "Hi", text = "There")
        )
        assertEquals(1, listener.active().size)

        service.onListenerDisconnected()
        assertTrue(listener.active().isEmpty())
        assertFalse(listener.connected.peek())

        process.owner.dispose()
        assertEquals(0, subscriberCount(listener.connected))
        assertEquals(0, subscriberCount(process.isForeground))
    }

    private fun installPackage(app: CrowApplication, packageName: String, label: String) {
        val appInfo =
            ApplicationInfo().apply {
                this.packageName = packageName
                this.nonLocalizedLabel = label
            }
        val pkgInfo =
            PackageInfo().apply {
                this.packageName = packageName
                this.applicationInfo = appInfo
            }
        shadowOf(app.packageManager).installPackage(pkgInfo)
    }

    private fun buildSbn(
        packageName: String,
        id: Int,
        title: String = "",
        text: String = "",
        postTime: Long = 1_700_000_000_000L,
        category: String? = null,
        visibility: Int = AndroidNotification.VISIBILITY_PRIVATE,
        flags: Int = 0,
        extras: Bundle? = null,
        actions: Array<AndroidNotification.Action>? = null,
    ): StatusBarNotification {
        val notif =
            AndroidNotification().apply {
                this.visibility = visibility
                this.category = category
                this.flags = flags
                this.actions = actions
                this.extras =
                    extras
                        ?: Bundle().apply {
                            if (title.isNotEmpty()) {
                                putCharSequence(AndroidNotification.EXTRA_TITLE, title)
                            }
                            if (text.isNotEmpty()) {
                                putCharSequence(AndroidNotification.EXTRA_TEXT, text)
                            }
                        }
            }
        @Suppress("DEPRECATION")
        return StatusBarNotification(
            packageName,
            packageName,
            id,
            null,
            1000,
            1000,
            0,
            notif,
            UserHandle.getUserHandleForUid(1000),
            postTime,
        )
    }
}
