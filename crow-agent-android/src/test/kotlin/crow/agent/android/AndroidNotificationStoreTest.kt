package crow.agent.android

import android.app.Notification as AndroidNotification
import android.content.Context
import android.os.Looper
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.NotificationListOutcome
import crow.agent.NotificationReadOutcome
import crow.agent.NotificationReplyOutcome
import crow.agent.SensitiveContentFilter
import crow.agent.TestAgentClock
import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.subscriberCount
import crow.system.CrowNotificationListenerService
import crow.system.FakeNotificationListener
import crow.system.NotificationMessageLine
import crow.system.NotificationReplyResult
import crow.system.PostedNotification
import crow.system.notificationListener
import crow.ui.node.CrowApplication
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Robolectric tests for [AndroidNotificationStore] and [AndroidNotificationBackend]
 * (`RAVEN-R8.md` §§3.2–3.4, §9.2, decisions 4–6):
 * default-empty allow-list, hard-excluded packages, defensive `VISIBILITY_SECRET` skip,
 * pre-write `SensitiveContentFilter` redaction verified against raw disk bytes, 100-item / 24-hour
 * retention with [TestAgentClock], kill/reload survival, clear-recent and disconnect wipe,
 * off-main-thread disk I/O, owner-scoped zero-leak cleanup, and active-only inline replies.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidNotificationStoreTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun posted(
        key: String,
        packageName: String = "com.whatsapp",
        appLabel: String = "WhatsApp",
        postedAtMillis: Long = 10_000L,
        category: String? = "msg",
        title: String = "Alice",
        text: String = "Hello!",
        messages: List<NotificationMessageLine> = emptyList(),
        canReply: Boolean = true,
        isOngoing: Boolean = false,
    ): PostedNotification =
        PostedNotification(
            key = key,
            packageName = packageName,
            appLabel = appLabel,
            postedAtMillis = postedAtMillis,
            category = category,
            title = title,
            text = text,
            messages = messages,
            canReply = canReply,
            isOngoing = isOngoing,
        )

    @Test
    fun allowListDefaultsEmptyFiltersIncomingAndRemovingAppWipesMemoryAndDisk() = runBlocking {
        val dir = tempDir("notif-allowlist")
        val allowFile = File(dir, "raven/notification_apps.json")
        val recentFile = File(dir, "noBackup/recent.json")
        val clock = TestAgentClock(initialMillis = 100_000L)

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            try {
                // Default allow-list is empty -> zero notifications captured.
                assertTrue(store.allowedPackagesSnapshot().isEmpty())
                listener.post(posted("k1", packageName = "com.whatsapp", postedAtMillis = 90_000L))
                store.awaitPendingWrites()
                assertTrue(store.list().isEmpty())

                // Allow-list WhatsApp only -> already-active k1 plus incoming k2 captured, Gmail ignored.
                assertTrue(store.setAllowed("com.whatsapp", true))
                assertTrue(allowFile.isFile, "Allow-list should be written at caller-supplied path")
                assertEquals(setOf("com.whatsapp"), store.allowedPackagesSnapshot())

                listener.post(posted("k2", packageName = "com.whatsapp", text = "WhatsApp msg", postedAtMillis = 95_000L))
                listener.post(posted("k3", packageName = "com.google.android.gm", appLabel = "Gmail", text = "Mail msg", postedAtMillis = 96_000L))
                store.awaitPendingWrites()

                val listed = store.list()
                assertEquals(2, listed.size)
                assertTrue(listed.all { it.packageName == "com.whatsapp" })
                assertTrue("WhatsApp msg" in recentFile.readText())
                assertFalse("Mail msg" in recentFile.readText())

                // Removing WhatsApp immediately wipes its entries from memory AND recent.json on disk.
                assertFalse(store.setAllowed("com.whatsapp", false))
                assertFalse("WhatsApp msg" in recentFile.readText()) // before any list() prunes
                assertTrue(store.list().isEmpty())
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun failedAllowListWriteLeavesMemoryDiskAndCaptureOnTheOldList() = runBlocking {
        val dir = tempDir("notif-allow-fail")
        val allowDir = File(dir, "raven")
        val allowFile = File(allowDir, "notification_apps.json")
        val recentFile = File(dir, "noBackup/recent.json")
        val clock = TestAgentClock(initialMillis = 100_000L)

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            try {
                assertTrue(store.setAllowed("com.google.android.gm", true))
                val before = allowFile.readText()

                // The folder turns read-only (stands in for a full disk): the write fails.
                assertTrue(allowDir.setWritable(false))
                try {
                    assertFailsWith<IOException> { store.setAllowed("com.whatsapp", true) }
                    assertFailsWith<IOException> { store.setAllowed("com.google.android.gm", false) }
                } finally {
                    allowDir.setWritable(true)
                }

                // Memory and disk both still hold the old list, so nothing is captured from an
                // app the screen shows as off, and Gmail is still on.
                assertEquals(before, allowFile.readText())
                assertEquals(setOf("com.google.android.gm"), store.allowedPackagesSnapshot())
                listener.post(posted("k1", packageName = "com.whatsapp", postedAtMillis = 95_000L))
                store.awaitPendingWrites()
                assertTrue(store.list().isEmpty())

                // Once the disk works again the same change goes through.
                assertTrue(store.setAllowed("com.whatsapp", true))
                assertEquals(setOf("com.google.android.gm", "com.whatsapp"), store.allowedPackagesSnapshot())
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun hardExcludedPackagesSelfPackageAndOngoingNotificationsAreNeverCaptured() = runBlocking {
        val dir = tempDir("notif-excluded")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val clock = TestAgentClock(initialMillis = 50_000L)

        // Pre-seed a tampered allow-list file containing hard-excluded packages and self package.
        allowFile.writeText(
            """{"version":1,"packages":["com.whatsapp","${context.packageName}","android","com.android.systemui","com.android.settings","com.android.phone","com.android.server.telecom","com.android.keychain"]}"""
        )

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            try {
                // Loading stripped every hard-excluded package and self package.
                assertEquals(setOf("com.whatsapp"), store.allowedPackagesSnapshot())

                // Explicit setAllowed calls for hard-excluded packages and self are rejected.
                val excluded =
                    listOf(context.packageName) + AndroidNotificationStore.HARD_EXCLUDED_PACKAGES
                for (pkg in excluded) {
                    assertTrue(store.isHardExcluded(pkg), "$pkg must be hard-excluded")
                    assertFalse(store.setAllowed(pkg, true), "$pkg must not be allow-listed")
                    listener.post(posted("k_$pkg", packageName = pkg, text = "System secret $pkg", postedAtMillis = 49_000L))
                }

                // Ongoing notification from allow-listed WhatsApp is skipped too.
                listener.post(
                    posted(
                        key = "k_ongoing",
                        packageName = "com.whatsapp",
                        text = "Ongoing voice call",
                        postedAtMillis = 49_500L,
                        isOngoing = true,
                    )
                )
                // Normal non-ongoing notification from allow-listed WhatsApp IS captured.
                listener.post(
                    posted(
                        key = "k_ok",
                        packageName = "com.whatsapp",
                        text = "Regular chat message",
                        postedAtMillis = 49_800L,
                        isOngoing = false,
                    )
                )
                store.awaitPendingWrites()

                val items = store.list()
                assertEquals(1, items.size)
                assertEquals("com.whatsapp", items.single().packageName)
                val disk = recentFile.readText()
                assertTrue("Regular chat message" in disk)
                assertFalse("Ongoing voice call" in disk)
                assertFalse("System secret" in disk)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun preWriteSensitiveContentFilterRedactsBeforeHittingDiskBytesAndEnforcesCaps() = runBlocking {
        val dir = tempDir("notif-redaction")
        val allowFile = File(dir, "notification_apps.json")
        val clock = TestAgentClock(initialMillis = 200_000L)

        // Verify default recentFile lives under noBackupFilesDir/crow-notifications/recent.json.
        val defaultRecent = AndroidNotificationStore.defaultRecentFile(context)
        assertEquals("recent.json", defaultRecent.name)
        assertEquals("crow-notifications", defaultRecent.parentFile?.name)
        assertEquals(context.noBackupFilesDir.canonicalFile, defaultRecent.parentFile?.parentFile?.canonicalFile)
        defaultRecent.delete()

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            try {
                store.setAllowed("com.chase.sig.android", true)

                val rawCard = "4111-1111-1111-1111"
                val rawToken = "sk-proj-1234567890abcdef1234567890"
                listener.post(
                    posted(
                        key = "k_bank",
                        packageName = "com.chase.sig.android",
                        appLabel = "Chase Mobile Banking Super Long Developer Label Over Fifty Characters",
                        postedAtMillis = 199_000L,
                        title = "Chase verification code 849201 " + "T".repeat(250),
                        text =
                            "Rent \$1,850.00 debited from account ending 4242. Available balance \$3,120.00. " +
                                "Card $rawCard. Key $rawToken. " +
                                "B".repeat(5_000),
                        messages =
                            (1..7).map { i ->
                                NotificationMessageLine(
                                    sender = "BankAgent-$i",
                                    text = if (i == 7) "Login code 554433" else "Line $i",
                                    timestampMillis = 190_000L + i * 100L,
                                )
                            },
                    )
                )
                store.awaitPendingWrites()

                // Read raw bytes directly from recent.json on disk!
                assertTrue(defaultRecent.isFile)
                val rawDiskText = defaultRecent.readBytes().toString(Charsets.UTF_8)

                for (secret in listOf("849201", "554433", "1,850.00", "4242", "3,120.00", rawCard, rawToken)) {
                    assertFalse(secret in rawDiskText, "Raw secret '$secret' must NEVER hit recent.json on disk")
                }
                assertTrue(SensitiveContentFilter.TOKEN_OTP_CODE in rawDiskText)
                assertTrue(SensitiveContentFilter.TOKEN_AMOUNT in rawDiskText)
                assertTrue(SensitiveContentFilter.TOKEN_ACCOUNT in rawDiskText)
                assertTrue(SensitiveContentFilter.TOKEN_CARD_NUMBER in rawDiskText)
                assertTrue(SensitiveContentFilter.TOKEN_CREDENTIAL in rawDiskText)
                // Decision 4: non-numeric bank alert text stays readable on disk.
                assertTrue("debited from account ending" in rawDiskText)

                // Verify caps and hiddenItems metadata on read().
                val id = store.list().single().id
                val read = store.read(listOf(id)).single()
                assertEquals(50, read.metadata.appLabel.length)
                assertEquals(5, read.messages.size)
                assertEquals("Line 3", read.messages.first().text)
                val hiddenByKind = read.hiddenItems.associate { it.kind to it.count }
                assertEquals(2, hiddenByKind[HiddenItemKind.OtpCode])
                assertEquals(3, hiddenByKind[HiddenItemKind.MoneyAmount])
                assertEquals(1, hiddenByKind[HiddenItemKind.CardNumber])
                assertEquals(1, hiddenByKind[HiddenItemKind.RawCredential])
            } finally {
                store.close()
                defaultRecent.delete()
            }
        }
    }

    @Test
    fun retentionEnforces100ItemCapAnd24HourTtlWithTestClock() = runBlocking {
        val dir = tempDir("notif-retention")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val start = 1_000_000_000L
        val clock = TestAgentClock(initialMillis = start)

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            try {
                store.setAllowed("com.whatsapp", true)

                // 1. Post 120 notifications -> only the newest 100 survive in memory and on disk.
                for (i in 1..120) {
                    listener.post(
                        posted(
                            key = "k_$i",
                            packageName = "com.whatsapp",
                            title = "Msg $i",
                            text = "Body $i",
                            postedAtMillis = start + i * 1_000L,
                        )
                    )
                }
                store.awaitPendingWrites()
                val all100 = store.list(limit = 50)
                assertEquals(50, all100.size)
                assertEquals("n_120", all100.first().id)
                // Read boundary IDs directly: n_21 is the oldest kept; n_20 was evicted!
                assertEquals(1, store.read(listOf("n_21")).size)
                assertTrue(store.read(listOf("n_20")).isEmpty())
                assertTrue("Body 120" in recentFile.readText())
                assertFalse("Body 20\"" in recentFile.readText())

                // 2. Advance clock to 24h after n_21 (still <= 24h), then +1 ms past 24h.
                val n21Time = start + 21 * 1_000L
                val n120Time = start + 120 * 1_000L
                clock.set(n21Time + AndroidNotificationStore.RETENTION_MILLIS)
                assertEquals(1, store.read(listOf("n_21")).size, "Exactly 24h old is still within TTL")

                clock.set(n21Time + AndroidNotificationStore.RETENTION_MILLIS + 1L)
                assertTrue(store.read(listOf("n_21")).isEmpty(), "24h + 1ms old must be pruned")
                assertEquals(1, store.read(listOf("n_120")).size, "Newer entry still within 24h")

                // Advance past 24h after n_120 -> everything pruned from memory and disk.
                clock.set(n120Time + AndroidNotificationStore.RETENTION_MILLIS + 1L)
                assertTrue(store.list().isEmpty())
                assertFalse("Body 120" in recentFile.readText())
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun storeSurvivesProcessKillReloadSupportsClearRecentAndWipesOnDisconnect() = runBlocking {
        val dir = tempDir("notif-kill-reload")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val clock = TestAgentClock(initialMillis = 100_000L)

        // Process 1: configure allow-list, capture two notifications, then simulate kill.
        val firstIds: List<String> =
            TestProcessHost().use { p1 ->
                val l1 = assertIs<FakeNotificationListener>(p1.notificationListener)
                l1.setConnected(true)
                val s1 = AndroidNotificationStore(context, p1, allowFile, recentFile, clock, Dispatchers.IO)
                try {
                    s1.setAllowed("com.whatsapp", true)
                    l1.post(posted("k1", title = "Alice", text = "First", postedAtMillis = 90_000L))
                    l1.post(posted("k2", title = "Bob", text = "Second", postedAtMillis = 95_000L))
                    s1.awaitPendingWrites()
                    s1.list().map { it.id }
                } finally {
                    s1.close()
                }
            }
        assertEquals(listOf("n_2", "n_1"), firstIds)

        // Process 2: fresh host and store reload allow-list and entries from disk; IDs stay monotonic.
        TestProcessHost().use { p2 ->
            val l2 = assertIs<FakeNotificationListener>(p2.notificationListener)
            l2.setConnected(true)
            val s2 = AndroidNotificationStore(context, p2, allowFile, recentFile, clock, Dispatchers.IO)
            try {
                assertEquals(setOf("com.whatsapp"), s2.allowedPackagesSnapshot())
                val reloaded = s2.list()
                assertEquals(listOf("n_2", "n_1"), reloaded.map { it.id })
                // Neither k1 nor k2 is active in the new listener's shade -> canReply is false!
                assertTrue(reloaded.all { !it.canReply })

                val readReloaded = s2.read(listOf("n_1", "n_2"))
                assertEquals(listOf("First", "Second"), readReloaded.map { it.text })

                // Posting a new notification assigns n_3 (monotonic, no collision).
                l2.post(posted("k3", title = "Cara", text = "Third", postedAtMillis = 99_000L))
                s2.awaitPendingWrites()
                assertEquals(listOf("n_3", "n_2", "n_1"), s2.list().map { it.id })

                // Clear-recent wipes memory and disk while keeping the allow-list.
                s2.clearRecent()
                assertTrue(s2.list().isEmpty())
                assertEquals(setOf("com.whatsapp"), s2.allowedPackagesSnapshot())
                assertFalse("Third" in recentFile.readText())

                // Post another, then revoke Notification Access (connected: true -> false) -> auto-wipes!
                l2.post(posted("k4", title = "Dan", text = "Before revoke", postedAtMillis = 99_500L))
                s2.awaitPendingWrites()
                assertEquals(1, s2.list().size)

                l2.setConnected(false)
                flush()
                s2.awaitPendingWrites()
                assertTrue(s2.list().isEmpty())
                assertFalse("Before revoke" in recentFile.readText())

                // Capture one more, then the process dies with access still on.
                l2.setConnected(true)
                flush()
                l2.post(posted("k5", title = "Ella", text = "Revoked while dead", postedAtMillis = 99_800L))
                s2.awaitPendingWrites()
                assertTrue("Revoked while dead" in recentFile.readText())
            } finally {
                s2.close()
            }
        }

        // Process 3: access was revoked while no process ran, so there is no true -> false edge.
        TestProcessHost().use { p3 ->
            val l3 = assertIs<FakeNotificationListener>(p3.notificationListener)
            l3.setConnected(false)
            val s3 = AndroidNotificationStore(context, p3, allowFile, recentFile, clock, Dispatchers.IO)
            try {
                s3.awaitPendingWrites()
                assertTrue(s3.list().isEmpty())
                assertFalse("Revoked while dead" in recentFile.readText())
                assertEquals(setOf("com.whatsapp"), s3.allowedPackagesSnapshot())
            } finally {
                s3.close()
            }
        }
    }

    @Test
    @Config(sdk = [35], application = CrowApplication::class)
    fun defensiveVisibilitySecretNotificationNeverReachesStoreOrDisk() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val dir = tempDir("notif-secret")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val clock = TestAgentClock(initialMillis = 50_000L)

        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()
        val store = AndroidNotificationStore(app, app.processHost, allowFile, recentFile, clock, Dispatchers.IO)
        try {
            service.onListenerConnected()
            assertTrue(store.setAllowed("com.example.messenger", true))

            // Post a VISIBILITY_SECRET StatusBarNotification from an allow-listed package.
            val secretNotif =
                AndroidNotification.Builder(app, "ch")
                    .setContentTitle("Secret Title")
                    .setContentText("TOP_SECRET_NEVER_PERSIST")
                    .setVisibility(AndroidNotification.VISIBILITY_SECRET)
                    .build()
            @Suppress("DEPRECATION") // Robolectric StatusBarNotification constructor for tests.
            val secretSbn =
                StatusBarNotification(
                    "com.example.messenger",
                    "com.example.messenger",
                    1,
                    null,
                    1000,
                    0,
                    0,
                    secretNotif,
                    UserHandle.getUserHandleForUid(1000),
                    49_000L,
                )
            service.onNotificationPosted(secretSbn)

            // Post a normal VISIBILITY_PRIVATE notification from the same package.
            val normalNotif =
                AndroidNotification.Builder(app, "ch")
                    .setContentTitle("Alice")
                    .setContentText("Visible message")
                    .setVisibility(AndroidNotification.VISIBILITY_PRIVATE)
                    .build()
            @Suppress("DEPRECATION")
            val normalSbn =
                StatusBarNotification(
                    "com.example.messenger",
                    "com.example.messenger",
                    2,
                    null,
                    1000,
                    0,
                    0,
                    normalNotif,
                    UserHandle.getUserHandleForUid(1000),
                    49_500L,
                )
            service.onNotificationPosted(normalSbn)
            store.awaitPendingWrites()

            val items = store.list()
            assertEquals(1, items.size)
            val captured = store.read(listOf(items.single().id)).single()
            assertEquals("Visible message", captured.text)
            val disk = recentFile.readText()
            assertFalse("TOP_SECRET_NEVER_PERSIST" in disk)
            assertTrue("Visible message" in disk)
        } finally {
            store.close()
            service.onListenerDisconnected()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun ownerScopedSubscriptionsLeaveZeroLeaksAndDiskWorkRunsOffMainThread() = runBlocking {
        val dir = tempDir("notif-owner-io")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val ioThreadName = AtomicReference<String?>(null)
        val executor =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "notif-store-io-worker").apply { isDaemon = true }
            }
        val ioDispatcher = executor.asCoroutineDispatcher()

        try {
            // 1. Explicit close() leaves zero subscribers on listener.connected.
            val p1 = TestProcessHost()
            val l1 = assertIs<FakeNotificationListener>(p1.notificationListener)
            l1.setConnected(true)
            val s1 =
                AndroidNotificationStore(
                    context = context,
                    process = p1,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = TestAgentClock(10_000L),
                    io = ioDispatcher,
                    filterMode = {
                        ioThreadName.set(Thread.currentThread().name)
                        crow.agent.SensitiveFilterMode.ExternalOnly
                    },
                )
            assertTrue(subscriberCount(l1.connected) > 0)
            s1.setAllowed("com.whatsapp", true)
            l1.post(posted("k1", text = "Hello", postedAtMillis = 9_000L))
            s1.awaitPendingWrites()
            val workerThread = ioThreadName.get().orEmpty()
            assertTrue(workerThread.startsWith("notif-store-io-worker"), "Expected IO worker thread, got '$workerThread'")
            assertFalse(Looper.getMainLooper().thread.name == workerThread)

            s1.close()
            assertEquals(0, subscriberCount(l1.connected))
            p1.close()

            // 2. Disposing process.owner cleans up subscriptions even without explicit store.close().
            val p2 = TestProcessHost()
            val l2 = assertIs<FakeNotificationListener>(p2.notificationListener)
            AndroidNotificationStore(context, p2, allowFile, recentFile, TestAgentClock(10_000L), ioDispatcher)
            assertTrue(subscriberCount(l2.connected) > 0)
            p2.close()
            assertEquals(0, subscriberCount(l2.connected))
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun ongoingNotificationsAlreadyInTheShadeAtStartAreNotCaptured() = runBlocking {
        val dir = tempDir("notif-ongoing-start")
        val allowFile = File(dir, "notification_apps.json").apply {
            parentFile?.mkdirs()
            writeText("""{"version":1,"packages":["com.whatsapp"]}""")
        }
        val recentFile = File(dir, "recent.json")
        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            listener.post(posted("k_call", text = "Ongoing voice call", postedAtMillis = 99_000L, isOngoing = true))
            listener.post(posted("k_msg", text = "Plain message", postedAtMillis = 99_500L))
            val store =
                AndroidNotificationStore(context, process, allowFile, recentFile, TestAgentClock(initialMillis = 100_000L), Dispatchers.IO)
            try {
                store.awaitPendingWrites()
                assertEquals(listOf("Plain message"), store.read(store.list().map { it.id }).map { it.text })
                assertFalse("Ongoing voice call" in recentFile.readText())
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun androidNotificationBackendRepliesOnlyWhenConnectedActiveAndAllowed() = runBlocking {
        val dir = tempDir("notif-backend")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val clock = TestAgentClock(initialMillis = 100_000L)

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            val store = AndroidNotificationStore(context, process, allowFile, recentFile, clock, Dispatchers.IO)
            val backend = AndroidNotificationBackend(store)
            try {
                // Disconnected -> every operation returns ListenerDisconnected.
                assertEquals(NotificationListOutcome.ListenerDisconnected, backend.list())
                assertEquals(NotificationReadOutcome.ListenerDisconnected, backend.read(listOf("n_1")))
                assertEquals(NotificationReplyOutcome.ListenerDisconnected, backend.reply("n_1", "Hi"))

                // Connect and allow WhatsApp.
                listener.setConnected(true)
                flush()
                store.setAllowed("com.whatsapp", true)

                // Post one replyable and one non-replyable notification.
                listener.post(posted("k_reply", title = "Alice", text = "Ping", postedAtMillis = 90_000L, canReply = true))
                listener.post(posted("k_noreply", title = "News", text = "Alert", postedAtMillis = 91_000L, canReply = false))
                store.awaitPendingWrites()

                val listed = assertIs<NotificationListOutcome.Found>(backend.list()).notifications
                assertEquals(2, listed.size)
                val replyId = listed.single { it.canReply }.id
                val noReplyId = listed.single { !it.canReply }.id

                // Active + allowed + canReply -> Sent!
                assertEquals(NotificationReplyOutcome.Sent, backend.reply(replyId, "On my way"))
                assertEquals(
                    listOf(FakeNotificationListener.RecordedReply("k_reply", "On my way")),
                    listener.sentReplies,
                )

                // Active + allowed + !canReply -> NoReplyAction.
                assertEquals(NotificationReplyOutcome.NoReplyAction, backend.reply(noReplyId, "Test"))

                // A notification that turned ongoing (a call, say) is no reply target, even if the
                // listener would accept the reply.
                listener.post(posted("k_call", title = "Carl", text = "Call me", postedAtMillis = 92_000L))
                store.awaitPendingWrites()
                val callId = assertIs<NotificationListOutcome.Found>(backend.list()).notifications.first().id
                listener.post(posted("k_call", title = "Carl", text = "Ongoing call", postedAtMillis = 92_500L, isOngoing = true))
                store.awaitPendingWrites()
                val sentBeforeCall = listener.sentReplies.size
                assertEquals(NotificationReplyOutcome.NotActive, backend.reply(callId, "Hello?"))
                assertEquals(sentBeforeCall, listener.sentReplies.size)

                // Listener returns Failed -> mapped to NotificationReplyOutcome.Failed.
                listener.nextReplyResults(NotificationReplyResult.Failed("RemoteInput error"))
                assertEquals(NotificationReplyOutcome.Failed, backend.reply(replyId, "Retry"))

                // Dismiss notification from shade -> still readable in 24h history with canReply=false,
                // and backend must stop at the store's active-key check without even calling listener.reply!
                val countBeforeDismiss = listener.sentReplies.size
                listener.remove("k_reply")
                store.awaitPendingWrites()
                val afterDismiss = assertIs<NotificationReadOutcome.Found>(backend.read(listOf(replyId))).notifications.single()
                assertFalse(afterDismiss.metadata.canReply)
                listener.nextReplyResults(NotificationReplyResult.Sent)
                assertEquals(NotificationReplyOutcome.NotActive, backend.reply(replyId, "Too late"))
                assertEquals(countBeforeDismiss, listener.sentReplies.size)

                // Remove app from allow-list -> reply refused (no longer allowed/active) and sends nothing!
                listener.post(posted("k_active2", title = "Bob", text = "Hey", postedAtMillis = 95_000L, canReply = true))
                store.awaitPendingWrites()
                val bobId = assertIs<NotificationListOutcome.Found>(backend.list()).notifications.first().id
                store.setAllowed("com.whatsapp", false)
                assertEquals(NotificationReplyOutcome.NotActive, backend.reply(bobId, "Blocked"))
                assertEquals(countBeforeDismiss, listener.sentReplies.size)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun allowingAppIngestsAlreadyActiveShadeNotificationsForNewlyAllowedOnly() = runBlocking {
        val dir = tempDir("notif-allow-active")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val now = 200_000_000L
        val clock = TestAgentClock(initialMillis = now)

        TestProcessHost().use { process ->
            val listener = assertIs<FakeNotificationListener>(process.notificationListener)
            listener.setConnected(true)
            val store =
                AndroidNotificationStore(
                    context = context,
                    process = process,
                    allowListFile = allowFile,
                    recentFile = recentFile,
                    clock = clock,
                    io = Dispatchers.IO,
                )
            val backend = AndroidNotificationBackend(store)
            try {
                // Notifications sitting in the shade before any app is allowed.
                listener.post(
                    posted(
                        key = "k_hoosh_ok",
                        packageName = "com.hooshone",
                        appLabel = "HooshOne",
                        postedAtMillis = now - 5_000L,
                        title = "HooshOne Alert",
                        text = "Verification code 849201 for \$42.00 transfer",
                        canReply = true,
                    )
                )
                listener.post(
                    posted(
                        key = "k_hoosh_ongoing",
                        packageName = "com.hooshone",
                        appLabel = "HooshOne",
                        postedAtMillis = now - 4_000L,
                        text = "ONGOING_HOOSH_TASK",
                        isOngoing = true,
                    )
                )
                listener.post(
                    posted(
                        key = "k_hoosh_expired",
                        packageName = "com.hooshone",
                        appLabel = "HooshOne",
                        postedAtMillis = now - AndroidNotificationStore.RETENTION_MILLIS - 1_000L,
                        text = "EXPIRED_HOOSH_MSG",
                    )
                )
                listener.post(
                    posted(
                        key = "k_other",
                        packageName = "com.example.other",
                        appLabel = "OtherApp",
                        postedAtMillis = now - 3_000L,
                        text = "OTHER_APP_SHADE_MSG",
                    )
                )
                listener.post(
                    posted(
                        key = "k_sys",
                        packageName = "com.android.systemui",
                        appLabel = "System UI",
                        postedAtMillis = now - 2_000L,
                        text = "SYSTEM_UI_MSG",
                    )
                )
                store.awaitPendingWrites()

                // Connected with an empty allow-list -> backend reports NoAppsAllowed and store is empty.
                assertEquals(NotificationListOutcome.NoAppsAllowed, backend.list())
                assertTrue(store.list().isEmpty())

                // Allowing HooshOne immediately ingests its eligible active shade notification with
                // pre-write redaction, skipping ongoing, expired, disallowed, and hard-excluded entries.
                assertTrue(store.setAllowed("com.hooshone", true))
                val listed = assertIs<NotificationListOutcome.Found>(backend.list()).notifications
                assertEquals(1, listed.size)
                val meta = listed.single()
                assertEquals("com.hooshone", meta.packageName)
                assertTrue(meta.canReply)

                val captured = store.read(listOf(meta.id)).single()
                assertTrue(SensitiveContentFilter.TOKEN_OTP_CODE in captured.text)
                assertTrue(SensitiveContentFilter.TOKEN_AMOUNT in captured.text)
                val disk = recentFile.readText()
                assertFalse("849201" in disk)
                assertFalse("42.00" in disk)
                assertFalse("ONGOING_HOOSH_TASK" in disk)
                assertFalse("EXPIRED_HOOSH_MSG" in disk)
                assertFalse("OTHER_APP_SHADE_MSG" in disk)
                assertFalse("SYSTEM_UI_MSG" in disk)

                // Active-key index is populated, so inline reply works immediately.
                assertEquals(NotificationReplyOutcome.Sent, backend.reply(meta.id, "Got it"))
                assertEquals(
                    listOf(FakeNotificationListener.RecordedReply("k_hoosh_ok", "Got it")),
                    listener.sentReplies,
                )

                // Re-calling setAllowed(pkg, true) on an already-allowed app does not resurrect cleared items.
                store.clearRecent()
                assertTrue(store.list().isEmpty())
                assertTrue(store.setAllowed("com.hooshone", true))
                assertTrue(store.list().isEmpty())

                // Bulk replace via setAllowedPackages wipes removed apps and ingests newly added ones.
                val replaced = store.setAllowedPackages(setOf("com.example.other", "com.android.systemui"))
                assertEquals(setOf("com.example.other"), replaced)
                val afterBulk = store.list()
                assertEquals(1, afterBulk.size)
                assertEquals("com.example.other", afterBulk.single().packageName)
                val bulkCaptured = store.read(listOf(afterBulk.single().id)).single()
                assertEquals("OTHER_APP_SHADE_MSG", bulkCaptured.text)
                assertFalse("SYSTEM_UI_MSG" in recentFile.readText())

                // When listener is disconnected, setAllowed must not ingest active shade entries.
                listener.setConnected(false)
                flush()
                store.awaitPendingWrites()
                listener.post(
                    posted(
                        key = "k_disc",
                        packageName = "com.example.third",
                        appLabel = "ThirdApp",
                        postedAtMillis = now - 1_000L,
                        text = "DISCONNECTED_SHADE_MSG",
                    )
                )
                assertTrue(store.setAllowed("com.example.third", true))
                assertTrue(store.list().isEmpty())
                assertFalse("DISCONNECTED_SHADE_MSG" in recentFile.readText())
                assertEquals(NotificationListOutcome.ListenerDisconnected, backend.list())
            } finally {
                store.close()
            }
        }
    }

    @Test
    @Config(sdk = [35], application = CrowApplication::class)
    fun allowingAppWithActiveSecretAndOngoingInServiceOnlyIngestsVisibleNonOngoing() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val dir = tempDir("notif-allow-secret-shade")
        val allowFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val clock = TestAgentClock(initialMillis = 50_000L)

        fun buildSbn(
            pkg: String,
            id: Int,
            title: String,
            text: String,
            visibility: Int = AndroidNotification.VISIBILITY_PRIVATE,
            ongoing: Boolean = false,
            postTime: Long = 49_000L,
        ): StatusBarNotification {
            val notif =
                AndroidNotification.Builder(app, "ch")
                    .setContentTitle(title)
                    .setContentText(text)
                    .setVisibility(visibility)
                    .setOngoing(ongoing)
                    .build()
            @Suppress("DEPRECATION") // Robolectric StatusBarNotification constructor for tests.
            return StatusBarNotification(
                pkg,
                pkg,
                id,
                null,
                1000,
                0,
                0,
                notif,
                UserHandle.getUserHandleForUid(1000),
                postTime,
            )
        }

        val service = Robolectric.buildService(CrowNotificationListenerService::class.java).create().get()
        val store = AndroidNotificationStore(app, app.processHost, allowFile, recentFile, clock, Dispatchers.IO)
        try {
            service.onListenerConnected()

            // Post notifications to the connected service BEFORE any app is allowed so they sit in
            // the listener's active shade snapshot while onPosted drops them.
            service.onNotificationPosted(
                buildSbn(
                    pkg = "com.example.messenger",
                    id = 1,
                    title = "Secret",
                    text = "TOP_SECRET_SHADE",
                    visibility = AndroidNotification.VISIBILITY_SECRET,
                    postTime = 49_100L,
                )
            )
            service.onNotificationPosted(
                buildSbn(
                    pkg = "com.example.messenger",
                    id = 2,
                    title = "Call",
                    text = "ONGOING_SHADE",
                    ongoing = true,
                    postTime = 49_200L,
                )
            )
            service.onNotificationPosted(
                buildSbn(
                    pkg = "com.example.messenger",
                    id = 3,
                    title = "HooshOne",
                    text = "Already sitting in shade",
                    postTime = 49_300L,
                )
            )
            service.onNotificationPosted(
                buildSbn(
                    pkg = "com.example.other",
                    id = 4,
                    title = "Other",
                    text = "DISALLOWED_SHADE",
                    postTime = 49_400L,
                )
            )
            store.awaitPendingWrites()
            assertTrue(store.list().isEmpty(), "Nothing should be captured before the app is allowed")

            assertTrue(store.setAllowed("com.example.messenger", true))
            val items = store.list()
            assertEquals(1, items.size)
            val captured = store.read(listOf(items.single().id)).single()
            assertEquals("Already sitting in shade", captured.text)

            val disk = recentFile.readText()
            assertTrue("Already sitting in shade" in disk)
            assertFalse("TOP_SECRET_SHADE" in disk)
            assertFalse("ONGOING_SHADE" in disk)
            assertFalse("DISALLOWED_SHADE" in disk)
        } finally {
            store.close()
            service.onListenerDisconnected()
        }
    }
}
