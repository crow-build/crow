package crow.system

import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class NotificationListenerFakeTest {

    @Test
    fun nonAndroidProcessHostAutoInstallsFakeAndSharesSpecialAccessSignal() {
        TestProcessHost().use { process ->
            val listener = process.notificationListener
            val fake = assertIs<FakeNotificationListener>(listener)
            assertSame(listener, process.notificationListener)
            assertSame(listener, process.get(NotificationListenerProcessKey))
            assertSame(
                listener.connected,
                process.permissions.special(SpecialAccess.NotificationListener),
            )
            assertFalse(listener.connected.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ listener.connected.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            fake.setConnected(true)
            flush()
            assertTrue(process.permissions.special(SpecialAccess.NotificationListener).peek())
            assertEquals(listOf(false, true), log)

            assertIs<FakePermissions>(process.permissions)
                .setSpecialAccess(SpecialAccess.NotificationListener, false)
            flush()
            assertFalse(listener.connected.peek())
            assertEquals(listOf(false, true, false), log)
        }

        // Pre-installed custom fake overrides lazy creation.
        TestProcessHost().use { process ->
            val custom = FakeNotificationListener(process).apply { setConnected(true) }
            process.put(NotificationListenerProcessKey, custom)
            assertSame(custom, process.notificationListener)
            assertTrue(process.notificationListener.connected.peek())
        }
    }

    @Test
    fun postRemoveListenersAndAppLabelCapAt50Chars() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeNotificationListener>(process.notificationListener)
            val posted = ArrayList<PostedNotification>()
            val removed = ArrayList<String>()

            val unsubPost = fake.onPosted { posted += it }
            val unsubRemove = fake.onRemoved { removed += it }

            val longLabel = "W".repeat(80)
            fake.post(
                PostedNotification(
                    key = "0|com.chat|1|null|1000",
                    packageName = "com.chat",
                    appLabel = longLabel,
                    postedAtMillis = 1_700_000_000_000L,
                    category = "msg",
                    title = "Alice",
                    text = "See you at 5",
                    messages = listOf(NotificationMessageLine("Alice", "See you at 5", 1_700_000_000_000L)),
                    canReply = true,
                )
            )

            assertEquals(1, fake.active().size)
            assertEquals(1, posted.size)
            assertEquals(PostedNotification.MAX_APP_LABEL_LENGTH, posted.single().appLabel.length)
            assertEquals("W".repeat(50), posted.single().appLabel)
            assertEquals(posted.single(), fake.active().single())

            // Removing an unknown key is a no-op.
            fake.remove("unknown-key")
            assertTrue(removed.isEmpty())

            fake.remove("0|com.chat|1|null|1000")
            assertTrue(fake.active().isEmpty())
            assertEquals(listOf("0|com.chat|1|null|1000"), removed)

            // Unsubscribe is idempotent and stops further delivery.
            unsubPost()
            unsubPost()
            unsubRemove()
            unsubRemove()

            fake.post(
                PostedNotification(
                    key = "k2",
                    packageName = "com.chat",
                    appLabel = "Chat",
                    postedAtMillis = 2L,
                )
            )
            fake.remove("k2")
            assertEquals(1, posted.size)
            assertEquals(1, removed.size)
        }
    }

    @Test
    fun replyHandlesSentNotActiveNoReplyActionBlankAndScriptedResults() = runBlocking {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeNotificationListener>(process.notificationListener)
            fake.post(
                PostedNotification(
                    key = "replyable",
                    packageName = "com.chat",
                    appLabel = "Chat",
                    postedAtMillis = 10L,
                    canReply = true,
                )
            )
            fake.post(
                PostedNotification(
                    key = "readonly",
                    packageName = "com.news",
                    appLabel = "News",
                    postedAtMillis = 20L,
                    canReply = false,
                )
            )

            assertFailsWith<IllegalArgumentException> { fake.reply("replyable", "") }
            assertFailsWith<IllegalArgumentException> { fake.reply("replyable", "   ") }

            assertEquals(NotificationReplyResult.NotActive, fake.reply("missing", "hello"))
            assertEquals(NotificationReplyResult.NoReplyAction, fake.reply("readonly", "hello"))
            assertEquals(NotificationReplyResult.Sent, fake.reply("replyable", "On my way"))
            assertEquals(
                listOf(FakeNotificationListener.RecordedReply("replyable", "On my way")),
                fake.sentReplies,
            )

            // Scripted FIFO outcomes override default resolution and only record Sent replies.
            fake.nextReplyResults(
                NotificationReplyResult.Failed("simulated error"),
                NotificationReplyResult.Sent,
            )
            assertEquals(
                NotificationReplyResult.Failed("simulated error"),
                fake.reply("replyable", "try 1"),
            )
            assertEquals(1, fake.sentReplies.size)

            assertEquals(NotificationReplyResult.Sent, fake.reply("replyable", "try 2"))
            assertEquals(
                listOf(
                    FakeNotificationListener.RecordedReply("replyable", "On my way"),
                    FakeNotificationListener.RecordedReply("replyable", "try 2"),
                ),
                fake.sentReplies,
            )

            fake.clearReplies()
            assertTrue(fake.sentReplies.isEmpty())
            fake.clearActive()
            assertTrue(fake.active().isEmpty())
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disposingOwnerLeavesZeroSubscribers() {
        val process = TestProcessHost()
        val connected = process.notificationListener.connected
        runWithOwner(process.owner) {
            effect({ connected.value }) { _, _ -> }
        }
        flush()
        assertTrue(subscriberCount(connected) > 0)

        process.owner.dispose()
        assertEquals(0, subscriberCount(connected))
    }
}
