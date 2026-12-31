@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.InboxEvent
import crow.agent.ModelErrorKind
import crow.agent.ModelProviderException
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.NotificationLevel
import crow.agent.OutboxKind
import crow.agent.Provenance
import crow.agent.QuietHours
import crow.agent.android.AgentNotifier
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.conversation.ConversationState
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.RavenNotificationOverride
import crow.raven.data.formatMinuteOfDay
import crow.raven.notify.RavenDeepLink
import crow.raven.notify.RavenNotifications
import crow.raven.notify.agentDeepLink
import crow.raven.notify.approvalDeepLink
import crow.raven.notify.parseRavenDeepLink
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.raven.settings.SettingsPage
import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.signals.Owner
import crow.signals.SignalInspector
import crow.signals.flush
import crow.signals.installSignalInspector
import crow.signals.subscriberCount
import crow.signals.uninstallSignalInspector
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.FakeNotifications
import crow.system.FakePermissions
import crow.system.Importance
import crow.system.NotificationStyle
import crow.system.NotificationsProcessKey
import crow.system.PermissionsProcessKey
import crow.system.SpecialAccess
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric and headless UI tests for Raven R6d outbox, notifications, deep links, settings, and
 * subscriber cleanup (`RAVEN-R6.md` §5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenR6dTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun awaitCondition(
        timeoutMs: Long = 10_000L,
        message: () -> String = { "Condition not met within ${timeoutMs}ms" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(2)
        }
    }

    private class NotifyRig(
        val dir: File = Files.createTempDirectory("r6d-rig").toFile().apply { deleteOnExit() },
        val outboxFile: File = File(dir, "outbox.json"),
        val store: ReactiveStore = ReactiveStore(InMemoryStoreBackend()),
        val ravens: Ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            },
        provider: FakeModelProvider = FakeModelProvider(listOf(ModelResponse("Background reply."))),
        initialForeground: Boolean = false,
        initialNowMs: Long = 100_000L,
        initialMinuteOfDay: Int = 12 * 60,
        recoverOnStart: Boolean = true,
        minIntervalMillis: Long = 0L,
        beforeNotifications: (TestChat) -> Unit = {},
    ) : AutoCloseable {
        val nowMs = AtomicLong(initialNowMs)
        val minuteOfDay = AtomicInteger(initialMinuteOfDay)
        val process = TestProcessHost(initialForeground = initialForeground, dataDir = dir.absolutePath)
        val fakeNotifications = FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val fakePermissions = FakePermissions(process).also { process.put(PermissionsProcessKey, it) }
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                customClock = { nowMs.addAndGet(10L) },
                recoverOnStart = recoverOnStart,
            )
                .also(beforeNotifications)
        val notifications =
            RavenNotifications(
                process = process,
                outboxFile = outboxFile,
                ravens = ravens,
                ravenReplies = checkNotNull(chat.ravenReplies),
                conversation = chat.state,
                store = store,
                settings = chat.settings,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = { nowMs.get() },
                minuteOfDay = { minuteOfDay.get() },
                minIntervalMillis = minIntervalMillis,
            )
        val primary: AgentProfile = checkNotNull(ravens.primary())

        override fun close() {
            notifications.close()
            chat.close()
        }
    }

    // --- 1. Background completion & watched raven suppression ------------------------------------

    @Test
    fun backgroundCompletionNotifiesOnceAndFailedRunDoesNotNotify() {
        val run1Entered = CountDownLatch(1)
        val run1Release = CountDownLatch(1)
        val run2Entered = CountDownLatch(1)
        val run2Release = CountDownLatch(1)
        val provider =
            FakeModelProvider { _, idx ->
                when (idx) {
                    0 -> {
                        run1Entered.countDown()
                        assertTrue(run1Release.await(5, TimeUnit.SECONDS))
                        ModelResponse("All done in background.")
                    }
                    else -> {
                        run2Entered.countDown()
                        assertTrue(run2Release.await(5, TimeUnit.SECONDS))
                        throw ModelProviderException(message = "Offline", kind = ModelErrorKind.Network)
                    }
                }
            }
        // User sends while in foreground, then leaves the app before the reply completes.
        NotifyRig(provider = provider, initialForeground = true).use { rig ->
            val convId = Ravens.conversationId(rig.primary.id)
            rig.chat.state.open(convId)
            assertTrue(rig.chat.send("Run in background"))
            awaitCondition { run1Entered.count == 0L }

            rig.process.setForeground(false)
            flush()
            run1Release.countDown()

            awaitCondition { "conversation:${rig.primary.id}" in rig.fakeNotifications.posted }
            val posted = rig.fakeNotifications.posted.getValue("conversation:${rig.primary.id}").notification
            assertEquals("raven:${rig.primary.id}", posted.channel)
            assertEquals("Huginn", posted.title)
            assertEquals("raven://agent/${rig.primary.id}", posted.onTap)
            val style = assertIs<NotificationStyle.Messaging>(posted.style)
            assertEquals(listOf("Huginn" to "All done in background."), style.messages.map { it.sender to it.text })
            val replyAction = posted.actions.single()
            assertEquals("Reply", replyAction.label)
            assertEquals(RavenNotifications.REPLY_HANDLER, replyAction.handler)
            assertTrue(replyAction.requireUnlocked)

            // Wait for run to finish and confirm it posted once (no duplicate on re-evaluate).
            awaitCondition { !rig.chat.state.isStreaming.peek() }
            rig.notifications.evaluate()
            flush()
            assertEquals(1, rig.fakeNotifications.posted.size)

            // Clear notification, start another run that fails in the background -> must NOT notify.
            rig.fakeNotifications.cancel("conversation:${rig.primary.id}")
            rig.process.setForeground(true)
            flush()
            assertTrue(rig.chat.send("This will fail"))
            awaitCondition { run2Entered.count == 0L }
            rig.process.setForeground(false)
            flush()
            run2Release.countDown()

            awaitCondition { !rig.chat.state.isStreaming.peek() }
            Thread.sleep(50)
            flush()
            assertNull(rig.fakeNotifications.posted["conversation:${rig.primary.id}"])
        }
    }

    @Test
    fun watchedRavenDoesNotNotifyAndOpeningNotifiedRavenClearsItsAlert() {
        val provider = FakeModelProvider(listOf(ModelResponse("First"), ModelResponse("Second")))
        NotifyRig(provider = provider, initialForeground = true).use { rig ->
            val huginn = rig.primary
            val muninn = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0)))
            flush()

            // Watching Huginn in the foreground: Huginn's completion never notifies.
            rig.chat.state.open(Ravens.conversationId(huginn.id))
            flush()
            assertTrue(rig.chat.send("While watching Huginn"))
            awaitCondition { !rig.chat.state.isStreaming.peek() }
            Thread.sleep(50)
            flush()
            assertNull(
                rig.fakeNotifications.posted["conversation:${huginn.id}"],
                "Watched raven in foreground must never notify",
            )

            // Still in foreground watching Huginn, Muninn finishes in background -> Muninn notifies!
            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = muninn.id,
                event = InboxEvent.TimerFired("t1", "Check", "Summarize", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { "conversation:${muninn.id}" in rig.fakeNotifications.posted }

            // Switching to Muninn in foreground clears Muninn's notification.
            rig.chat.state.open(Ravens.conversationId(muninn.id))
            awaitCondition { "conversation:${muninn.id}" !in rig.fakeNotifications.posted }
        }
    }

    // --- 2. Recovered approval after restart: dedup + Review & Deny only (no Allow) --------------

    @Test
    fun recoveredApprovalAfterRestartPostsExactlyOneNotificationWithReviewAndDenyOnly() {
        val dir = tempDir("r6d-recover-approval")
        val outboxFile = File(dir, "outbox.json")
        val ravensDir = File(dir, "ravens")
        val ravens1 =
            Ravens(AgentDirectory(ravensDir)).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            }
        val primary = checkNotNull(ravens1.primary())

        // Seed a paused approval in events.wal from before process death.
        val wal = File(ravens1.directory.home(primary.id).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 10_000L))
            log.append(AgentEvent.UserMessage("u1", "Remember tea", Provenance.Trusted, 10_010L))
            log.append(
                AgentEvent.AssistantMessage(
                    runId = "run_1",
                    text = "",
                    toolCalls =
                        listOf(
                            ModelToolCall(
                                "c1",
                                "write",
                                """{"path":"memory/tea.md","content":"green tea"}""",
                            )
                        ),
                    timestampMillis = 10_020L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/tea.md","content":"green tea"}""",
                    tainted = true,
                    timestampMillis = 10_030L,
                )
            )
            log.append(
                AgentEvent.ApprovalRequested(
                    approvalId = "apr_recover_1",
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/tea.md","content":"green tea"}""",
                    reason = "Tainted run requires approval",
                    tainted = true,
                    timestampMillis = 10_040L,
                )
            )
            log.append(AgentEvent.RunPaused("run_1", "apr_recover_1", 10_050L))
        }

        // First restart: recovery settles the approval before RavenNotifications subscribes, so only
        // its startup scan sees it -> posts once with Review + Deny.
        val expectedApprovalKey = AgentNotifier.approvalKey(primary.id, "apr_recover_1")
        NotifyRig(
            dir = dir,
            outboxFile = outboxFile,
            ravens = ravens1,
            initialForeground = false,
            recoverOnStart = true,
            beforeNotifications = { chat ->
                awaitCondition {
                    checkNotNull(chat.ravenReplies).host.observe(primary.id).peek()?.status ==
                        AgentRunStatus.WaitingForApproval
                }
            },
        ).use { rig1 ->
            awaitCondition { expectedApprovalKey in rig1.fakeNotifications.posted }
            val notif = rig1.fakeNotifications.posted.getValue(expectedApprovalKey).notification
            assertEquals("raven:${primary.id}", notif.channel)
            assertEquals("Huginn", notif.title)
            assertTrue("Save memory/tea.md?" in notif.text)
            assertEquals("raven://agent/${primary.id}/approval/apr_recover_1", notif.onTap)
            assertEquals(listOf("Review", "Deny"), notif.actions.map { it.label })
            assertTrue(notif.actions.none { it.label.equals("Allow", ignoreCase = true) })
            assertEquals("raven://agent/${primary.id}/approval/apr_recover_1", notif.actions[0].open)
            assertEquals(RavenNotifications.DENY_HANDLER, notif.actions[1].handler)
            assertTrue(notif.actions[1].requireUnlocked)
            assertEquals(1, rig1.fakeNotifications.posted.size)
        }

        // Second restart over the SAME outbox.json + AgentDirectory: AgentHost re-announces
        // apr_recover_1 again, but outbox dedup by "apr:<ravenId>:apr_recover_1" prevents a second alert.
        val ravens2 = Ravens(AgentDirectory(ravensDir))
        NotifyRig(
            dir = dir,
            outboxFile = outboxFile,
            ravens = ravens2,
            initialForeground = false,
            recoverOnStart = true,
        ).use { rig2 ->
            awaitCondition {
                checkNotNull(rig2.chat.ravenReplies).host.observe(primary.id).peek()?.status ==
                    AgentRunStatus.WaitingForApproval
            }
            Thread.sleep(60)
            flush()
            assertTrue(
                rig2.fakeNotifications.posted.isEmpty(),
                "Second restart must deduplicate $expectedApprovalKey and not re-post a duplicate alert",
            )
            assertEquals(listOf(expectedApprovalKey), rig2.notifications.outbox.shown.map { it.key })
        }
    }

    // --- 3. Inline Reply & Deny actions ----------------------------------------------------------

    @Test
    fun inlineReplyLandsInInboxShowsInConversationAndClearsSpinner() = runBlocking {
        val seenPrompts = ArrayList<String>()
        val provider =
            FakeModelProvider { req, idx ->
                seenPrompts += req.messages.lastOrNull()?.content.orEmpty()
                if (idx == 0) ModelResponse("Should I book it?")
                else ModelResponse("Booked!")
            }
        NotifyRig(provider = provider, initialForeground = false).use { rig ->
            val primary = rig.primary
            val convId = Ravens.conversationId(primary.id)
            // Start via timer while no conversation is open in UI.
            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = primary.id,
                event = InboxEvent.TimerFired("t1", "Flight", "Ask user", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { "conversation:${primary.id}" in rig.fakeNotifications.posted }

            // Submit inline reply from notification shade.
            rig.fakeNotifications.reply("conversation:${primary.id}", "Reply", "Yes, book it")

            // Spinner cleared and user reply appended with sender = null.
            val afterReply = rig.fakeNotifications.posted.getValue("conversation:${primary.id}")
            assertFalse(afterReply.replySpinnerActive)
            val style = assertIs<NotificationStyle.Messaging>(afterReply.notification.style)
            assertTrue(style.messages.any { it.sender == null && it.text == "Yes, book it" })

            // Agent receives the inline reply via InboxEvent.UserMessage and replies "Booked!".
            awaitCondition {
                rig.chat.repository.loadMessages(convId).any {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete && it.text == "Booked!"
                }
            }
            assertTrue(seenPrompts.any { "Yes, book it" in it })

            // Opening the conversation shows both the inline user reply and the raven's response in order.
            rig.chat.state.open(convId)
            val msgs = rig.chat.state.messages.peek()
            val userIdx = msgs.indexOfLast { it.role == MessageRole.User && it.text.peek() == "Yes, book it" }
            val replyIdx = msgs.indexOfLast { it.role == MessageRole.Assistant && it.text.peek() == "Booked!" }
            assertTrue(userIdx >= 0, "Inline reply must be saved in conversation")
            assertTrue(replyIdx > userIdx, "Raven's reply must follow the inline user reply")
        }
    }

    @Test
    fun denyActionResolvesPendingApprovalAndCancelsNotification() = runBlocking {
        val provider =
            FakeModelProvider { req, idx ->
                when (idx) {
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"memory/out.md","content":"secret"}""",
                                    )
                                ),
                        )
                    else -> {
                        val toolMsg = req.messages.lastOrNull()?.content.orEmpty()
                        ModelResponse(if ("denied" in toolMsg.lowercase()) "Understood, cancelled." else "Unexpected: $toolMsg")
                    }
                }
            }
        NotifyRig(provider = provider, initialForeground = false).use { rig ->
            val primary = rig.primary
            val convId = Ravens.conversationId(primary.id)
            // Untrusted external timer taints the run so `write` pauses for approval.
            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = primary.id,
                event = InboxEvent.TimerFired("t1", "Untrusted", "Write file", 100_000L, Provenance.Untrusted),
                wake = true,
                canStartForeground = true,
            )

            awaitCondition { rig.fakeNotifications.posted.keys.any { it.startsWith("apr:") } }
            val aprNotifId = rig.fakeNotifications.posted.keys.first { it.startsWith("apr:") }

            // Locked phone refuses Deny.
            rig.fakeNotifications.setDeviceLocked(true)
            rig.fakeNotifications.tap(aprNotifId, "Deny")
            flush()
            assertEquals(
                AgentRunStatus.WaitingForApproval,
                checkNotNull(rig.chat.ravenReplies).host.observe(primary.id).peek()?.status,
            )

            // Unlocked phone delivers Deny -> resolves approval, cancels notification, completes run.
            rig.fakeNotifications.setDeviceLocked(false)
            rig.fakeNotifications.tap(aprNotifId, "Deny")

            awaitCondition { aprNotifId !in rig.fakeNotifications.posted }
            awaitCondition {
                rig.chat.repository.loadMessages(convId).lastOrNull()?.let {
                    it.role == MessageRole.Assistant && it.status == MessageStatus.Complete
                } == true
            }
            assertEquals("Understood, cancelled.", rig.chat.repository.loadMessages(convId).last().text)
            assertFalse(File(rig.ravens.directory.home(primary.id).workspace, "memory/out.md").exists())
        }
    }

    // --- 4. Muted level & Quiet hours ------------------------------------------------------------

    @Test
    fun mutedLevelPostsNothingForProactiveRuns() {
        val provider = FakeModelProvider(listOf(ModelResponse("Quietly finished.")))
        NotifyRig(provider = provider, initialForeground = false).use { rig ->
            val primary = rig.primary
            rig.chat.settings.notificationLevel.value = NotificationLevel.Muted
            flush()

            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = primary.id,
                event = InboxEvent.TimerFired("t1", "Morning", "Briefing", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition {
                rig.chat.repository.loadMessages(Ravens.conversationId(primary.id)).lastOrNull()?.status ==
                    MessageStatus.Complete
            }
            Thread.sleep(60)
            flush()
            assertTrue(
                rig.fakeNotifications.posted.isEmpty(),
                "Muted raven must not post proactive notifications",
            )
        }
    }

    @Test
    fun aRunThatJoinsThePersonsMessageWithATimerCountsAsProactive() {
        val provider =
            FakeModelProvider(listOf(ModelResponse("Timer and message."), ModelResponse("Just the message.")))
        NotifyRig(provider = provider, initialForeground = false).use { rig ->
            val primary = rig.primary
            val convId = Ravens.conversationId(primary.id)
            val host = checkNotNull(rig.chat.ravenReplies).host
            rig.chat.settings.notificationLevel.value = NotificationLevel.Muted
            flush()

            // The person's message and a timer drain into one run: a Muted raven stays silent.
            host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u1", "Also this", Provenance.Trusted, 100_000L),
                wake = false,
                canStartForeground = true,
            )
            host.enqueue(
                agentId = primary.id,
                event = InboxEvent.TimerFired("t1", "Tea", "Check the tea", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            val outbox = rig.notifications.outbox
            fun messages() = (outbox.pending + outbox.shown).filter { it.kind == OutboxKind.Message }
            awaitCondition { messages().size == 1 }
            assertTrue(messages().single().proactive, "A run a timer joined is proactive")

            // The person's message alone is a direct reply, which notifies even when Muted.
            host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u2", "Only me", Provenance.Trusted, 100_100L),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { messages().size == 2 }
            assertFalse(messages().last().proactive, "The person's message alone is a direct reply")
            awaitCondition { "conversation:${primary.id}" in rig.fakeNotifications.posted }
        }
    }

    @Test
    fun perRavenOverrideMutesOnlyThatRaven() {
        val provider = FakeModelProvider(listOf(ModelResponse("From Huginn"), ModelResponse("From Muninn")))
        NotifyRig(provider = provider, initialForeground = false).use { rig ->
            val huginn = rig.primary
            val muninn = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0)))
            rig.chat.settings.setRavenNotificationOverride(
                muninn.id,
                RavenNotificationOverride(level = NotificationLevel.Muted),
            )
            flush()

            val host = checkNotNull(rig.chat.ravenReplies).host
            host.enqueue(
                agentId = huginn.id,
                event = InboxEvent.TimerFired("t1", "H", "Go", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            host.enqueue(
                agentId = muninn.id,
                event = InboxEvent.TimerFired("t2", "M", "Go", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )

            awaitCondition { "conversation:${huginn.id}" in rig.fakeNotifications.posted }
            awaitCondition {
                rig.chat.repository.loadMessages(Ravens.conversationId(muninn.id)).lastOrNull()?.status ==
                    MessageStatus.Complete
            }
            Thread.sleep(60)
            flush()
            assertNull(rig.fakeNotifications.posted["conversation:${muninn.id}"])
        }
    }

    @Test
    fun quietHoursHoldProactiveItemUntilTheyEnd() {
        val provider = FakeModelProvider(listOf(ModelResponse("Overnight summary.")))
        // Start at 23:00 while quiet hours are 22:00–07:00.
        NotifyRig(
            provider = provider,
            initialForeground = false,
            initialNowMs = 1_000_000L,
            initialMinuteOfDay = 23 * 60,
        ).use { rig ->
            val primary = rig.primary
            rig.chat.settings.quietHoursEnabled.value = true
            rig.chat.settings.quietHoursStartMinute.value = 22 * 60
            rig.chat.settings.quietHoursEndMinute.value = 7 * 60
            flush()

            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = primary.id,
                event = InboxEvent.TimerFired("t1", "Night", "Summarize", 1_000_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition {
                rig.chat.repository.loadMessages(Ravens.conversationId(primary.id)).lastOrNull()?.status ==
                    MessageStatus.Complete
            }
            awaitCondition { rig.notifications.outbox.pending.any { it.agentId == primary.id } }
            assertTrue(
                rig.fakeNotifications.posted.isEmpty(),
                "Item must be held while inside quiet hours",
            )

            // Advance past 07:00 and re-evaluate -> held item goes out!
            rig.nowMs.addAndGet(8 * 60 * 60 * 1000L)
            rig.minuteOfDay.set(7 * 60)
            rig.notifications.evaluate()
            awaitCondition { "conversation:${primary.id}" in rig.fakeNotifications.posted }
            val style =
                assertIs<NotificationStyle.Messaging>(
                    rig.fakeNotifications.posted.getValue("conversation:${primary.id}").notification.style
                )
            assertEquals("Overnight summary.", style.messages.single().text)
        }
    }

    // --- 5. Channel lifecycle: create, rename, delete --------------------------------------------

    @Test
    fun ravenCreateRenameAndDeleteManageNotificationChannels() {
        NotifyRig().use { rig ->
            val huginn = rig.primary
            // Primary created at Default importance.
            val primaryChannel = assertNotNull(rig.fakeNotifications.channels["raven:${huginn.id}"])
            assertEquals("Huginn", primaryChannel.name)
            assertEquals(Importance.Default, primaryChannel.importance)

            // New specialist created at Low importance ("start quiet").
            val shopper =
                rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Shopper", "🛒", 0)))
            flush()
            val shopperChannel = assertNotNull(rig.fakeNotifications.channels["raven:${shopper.id}"])
            assertEquals("Shopper", shopperChannel.name)
            assertEquals(Importance.Low, shopperChannel.importance)

            // Renaming updates the channel name.
            rig.ravens.update(shopper.copy(identity = shopper.identity.copy(name = "Groceries")))
            flush()
            assertEquals("Groceries", rig.fakeNotifications.channels.getValue("raven:${shopper.id}").name)

            // Setting an override then deleting removes channel, notifications, outbox entries, and override.
            rig.chat.settings.setRavenNotificationOverride(
                shopper.id,
                RavenNotificationOverride(level = NotificationLevel.Chatty),
            )
            rig.ravens.delete(shopper.id)
            flush()
            assertNull(rig.fakeNotifications.channels["raven:${shopper.id}"])
            assertTrue(rig.chat.settings.ravenNotificationOverride(shopper.id).isDefault)
        }
    }

    // --- 6. Deep link parsing & headless routing -------------------------------------------------

    @Test
    fun deepLinkParserHandlesAgentApprovalAndRejectsMalformedLinks() {
        assertEquals(RavenDeepLink.Agent("huginn"), parseRavenDeepLink(agentDeepLink("huginn")))
        assertEquals(RavenDeepLink.Agent("huginn"), parseRavenDeepLink("raven://agent/huginn/"))
        assertEquals(
            RavenDeepLink.Approval("huginn", "apr_42"),
            parseRavenDeepLink(approvalDeepLink("huginn", "apr_42")),
        )
        assertNull(parseRavenDeepLink("raven://agent/"))
        assertNull(parseRavenDeepLink("raven://other/huginn"))
        assertNull(parseRavenDeepLink("https://example.com/agent/huginn"))
        assertNull(parseRavenDeepLink("raven://agent/huginn/extra/1/2"))
        assertNull(parseRavenDeepLink("raven://agent/huginn/approval/"))
    }

    @Test
    fun deepLinksOpenRightRavenAndApprovalAndIgnoreUnknownIds() {
        val dir = tempDir("r6d-deeplink-ui")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
                create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0xFF0EA5E9.toInt())))
            }
        val huginn = checkNotNull(ravens.primary())
        val muninn = checkNotNull(ravens.list.peek().first { !it.primary })

        // Seed Muninn with an older conversation and a pending approval at the bottom.
        val muninnConv = Ravens.conversationId(muninn.id)
        val repo = ConversationRepository(store)
        val conv = Conversation(muninnConv, "Muninn", 1L, 50L)
        repeat(12) { i ->
            repo.saveMessage(
                ChatMessage("u$i", muninnConv, MessageRole.User, "Prompt number $i\nLine 2\nLine 3", createdAtMs = i * 2L + 1L),
                conv,
            )
            repo.saveMessage(
                ChatMessage("a$i", muninnConv, MessageRole.Assistant, "Answer number $i\nLine 2\nLine 3", createdAtMs = i * 2L + 2L),
                conv,
            )
        }
        val wal = File(ravens.directory.home(muninn.id).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), 100L))
            log.append(AgentEvent.UserMessage("u-apr", "Save note", Provenance.Trusted, 101L))
            log.append(
                AgentEvent.AssistantMessage(
                    runId = "run_1",
                    text = "",
                    toolCalls =
                        listOf(
                            ModelToolCall("c1", "write", """{"path":"memory/plan.md","content":"hello"}""")
                        ),
                    timestampMillis = 102L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/plan.md","content":"hello"}""",
                    tainted = true,
                    timestampMillis = 103L,
                )
            )
            log.append(
                AgentEvent.ApprovalRequested(
                    approvalId = "apr_deep_1",
                    runId = "run_1",
                    callId = "c1",
                    toolName = "write",
                    argumentsJson = """{"path":"memory/plan.md","content":"hello"}""",
                    reason = "Needs review",
                    tainted = true,
                    timestampMillis = 104L,
                )
            )
            log.append(AgentEvent.RunPaused("run_1", "apr_deep_1", 105L))
        }

        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val settings = ChatSettings(store, BackendMode.Fake)
        val keys = ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore())
        val fake = FakeBackend(synchronous = true)
        val fakeImg = FakeImageBackend(synchronous = true)
        val backends = ChatBackends(fake, fake, fakeImg, fakeImg)
        val images = ImageStore(MediaRepository(store), File(dir, "media"))
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ConversationRepository>(repo)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(keys)
                replace<Ravens>(ravens)
                replace<ChatBackends>(backends)
                replace<ImageStore>(images)
            }

        try {
            // Ensure RavenReplies recovers Muninn's approval.
            graph.ravenReplies
            awaitCondition {
                graph.ravenReplies.host.observe(muninn.id).peek()?.status == AgentRunStatus.WaitingForApproval
            }

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.Settings)
                }
                .use { app ->
                    app.settle()
                    assertNotNull(onScreen(app, "About Raven"), "Starts on Settings")

                    // Unknown id is ignored safely: stays on Settings.
                    app.openDeepLink("raven://agent/does-not-exist")
                    app.settle()
                    assertNotNull(onScreen(app, "About Raven"))

                    // Deep link to Huginn pops Settings and opens Huginn's conversation.
                    app.openDeepLink("raven://agent/${huginn.id}")
                    app.settle()
                    assertEquals(Ravens.conversationId(huginn.id), graph.conversation.activeConversationId.peek())
                    assertNotNull(onScreen(app, "Huginn"))

                    // Deep link to Muninn's approval switches to Muninn and scrolls the approval card into view.
                    app.openDeepLink("raven://agent/${muninn.id}/approval/apr_deep_1")
                    app.frames(20)
                    assertEquals(muninnConv, graph.conversation.activeConversationId.peek())
                    assertNotNull(
                        onScreen(app, "Save memory/plan.md?"),
                        "Approval deep link must show Muninn's pending approval card on screen",
                    )

                    // Scroll way up away from the approval card, then re-fire the same approval deep link:
                    // must scroll back down to the pending approval card!
                    repeat(6) {
                        app.drag(200f, 250f, 200f, 750f)
                        app.frames(10)
                    }
                    assertNull(onScreen(app, "Save memory/plan.md?"), "Scrolled away from approval")
                    app.openDeepLink("raven://agent/${muninn.id}/approval/apr_deep_1")
                    app.frames(20)
                    assertNotNull(
                        onScreen(app, "Save memory/plan.md?"),
                        "Re-opening approval deep link must scroll back to the pending approval",
                    )
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 7. Settings UI, Raven Editor UI & Permission flow ---------------------------------------

    @Test
    fun settingsNotificationsSectionEditorRowAndDeniedPermissionBanner() {
        val dir = tempDir("r6d-settings-ui")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            }
        val huginn = checkNotNull(ravens.primary())
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val fakePerms = FakePermissions(process).also { process.put(PermissionsProcessKey, it) }
        fakePerms.setSpecialAccess(SpecialAccess.Notifications, false)
        fakePerms.setStatus(RavenNotifications.POST_NOTIFICATIONS_PERMISSION, PermissionStatus.Denied)
        val settings = ChatSettings(store, BackendMode.Fake)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                replace<ImageStore>(ImageStore(MediaRepository(store), File(dir, "media")))
            }

        try {
            // 1. SettingsScreen shows NOTIFICATIONS section, denied banner, level picker, and quiet hours.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.SettingsSection(SettingsPage.Notifications))
                }
                .use { app ->
                    app.setPermission(
                        RavenNotifications.POST_NOTIFICATIONS_PERMISSION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )
                    app.settle()
                    scrollTo(app, "Allow notifications")
                    assertNotNull(onScreen(app, "Notifications are off"))
                    assertNotNull(onScreen(app, "Allow notifications"))

                    // Tapping Allow notifications requests POST_NOTIFICATIONS.
                    tapVisible(app, "Allow notifications")
                    app.settle()
                    assertEquals(
                        PermissionStatus.Granted,
                        fakePerms.status(RavenNotifications.POST_NOTIFICATIONS_PERMISSION).peek(),
                    )

                    // Simulate permanent denial -> offers Open settings button instead.
                    fakePerms.setStatus(
                        RavenNotifications.POST_NOTIFICATIONS_PERMISSION,
                        PermissionStatus.PermanentlyDenied,
                    )
                    app.settle()
                    assertNotNull(onScreen(app, "Open settings"))
                    tapVisible(app, "Open settings")
                    app.settle()
                    assertEquals(SpecialAccess.Notifications, fakePerms.lastOpenedSettings)

                    // Grant notifications -> banner disappears.
                    fakePerms.setStatus(
                        RavenNotifications.POST_NOTIFICATIONS_PERMISSION,
                        PermissionStatus.Granted,
                    )
                    fakePerms.setSpecialAccess(SpecialAccess.Notifications, true)
                    app.settle()
                    assertNull(onScreen(app, "Notifications are off"))

                    // Default level is Balanced (6/day); switch to Quiet (2/day).
                    scrollTo(app, "Quiet hours")
                    assertEquals(NotificationLevel.Balanced, settings.notificationLevel.peek())
                    tapVisible(app, "Quiet")
                    app.settle()
                    assertEquals(NotificationLevel.Quiet, settings.notificationLevel.peek())
                    assertNotNull(onScreen(app, "Up to 2 proactive alerts / day"))

                    // Quiet hours default off; toggle on reveals start/end time rows and adjusts them.
                    assertFalse(settings.quietHoursEnabled.peek())
                    assertNull(onScreen(app, "Quiet hours start"))
                    tap(
                        app,
                        checkNotNull(
                            visibleBounds(app) { label, info ->
                                info.isCheckable && label != null && "Quiet hours" in label
                            }
                        ) { "No Quiet hours switch" },
                    )
                    app.settle()
                    assertTrue(settings.quietHoursEnabled.peek())
                    scrollTo(app, "Quiet hours end")
                    assertEquals("22:00", formatMinuteOfDay(settings.quietHoursStartMinute.peek(), Locale.UK))
                    assertEquals("07:00", formatMinuteOfDay(settings.quietHoursEndMinute.peek(), Locale.UK))
                    tapVisible(app, "Later Quiet hours start")
                    app.settle()
                    assertEquals("22:30", formatMinuteOfDay(settings.quietHoursStartMinute.peek(), Locale.UK))
                    assertEquals(QuietHours(22 * 60 + 30, 7 * 60), settings.defaultQuietHours())
                }

            // 2. RavenEditorScreen shows per-raven NOTIFICATIONS row and persists overrides on Save.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.EditRaven(huginn.id))
                }
                .use { app ->
                    app.settle()
                    scrollTo(app, "NOTIFICATIONS")
                    // The row formats times in the device locale, so build the label the same way.
                    val quietRow = "Quiet · Quiet ${formatMinuteOfDay(22 * 60 + 30)}–${formatMinuteOfDay(7 * 60)}"
                    assertNotNull(onScreen(app, quietRow))
                    tapVisible(app, quietRow)
                    app.settle()
                    scrollTo(app, "Chatty (20/day)")
                    tapVisible(app, "Chatty (20/day)")
                    app.settle()
                    assertTrue(
                        settings.ravenNotificationOverride(huginn.id).isDefault,
                        "Override must not save before tapping Save",
                    )
                    tapVisible(app, "Save")
                    app.settle()
                    assertEquals(
                        NotificationLevel.Chatty,
                        settings.ravenNotificationOverride(huginn.id).level,
                    )
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 7b. First foreground run requests POST_NOTIFICATIONS once ------------------------------

    @Test
    fun firstForegroundRavenRunRequestsNotificationPermissionOnce() {
        val dir = tempDir("r6d-first-run-perm")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            }
        val huginn = checkNotNull(ravens.primary())
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val fakePerms = FakePermissions(process).also { process.put(PermissionsProcessKey, it) }
        fakePerms.setStatus(RavenNotifications.POST_NOTIFICATIONS_PERMISSION, PermissionStatus.Denied)
        val settings = ChatSettings(store, BackendMode.Fake)
        val fake = FakeBackend(synchronous = true)
        val fakeImg = FakeImageBackend(synchronous = true)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImg, fakeImg))
                replace<ImageStore>(ImageStore(MediaRepository(store), File(dir, "media")))
            }

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.Home)
                }
                .use { app ->
                    app.setPermission(
                        RavenNotifications.POST_NOTIFICATIONS_PERMISSION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )
                    app.settle()
                    assertFalse(settings.notificationPermissionPrompted.peek())
                    assertEquals(
                        PermissionStatus.Denied,
                        fakePerms.status(RavenNotifications.POST_NOTIFICATIONS_PERMISSION).peek(),
                    )

                    graph.conversation.open(Ravens.conversationId(huginn.id))
                    assertTrue(graph.conversation.send("Hello Huginn"))
                    app.settle()

                    assertTrue(
                        settings.notificationPermissionPrompted.peek(),
                        "A raven's first finished reply must mark permission as prompted",
                    )
                    assertEquals(
                        PermissionStatus.Granted,
                        fakePerms.status(RavenNotifications.POST_NOTIFICATIONS_PERMISSION).peek(),
                        "A raven's first finished reply must request POST_NOTIFICATIONS",
                    )
                    awaitCondition { !graph.conversation.isStreaming.peek() }
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 8. Subscriber release on close (zero reactive leaks) ------------------------------------

    @Test
    fun closeReleasesAllReactiveSubscribers() {
        val dir = tempDir("r6d-leaks")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            }
        val process = TestProcessHost(initialForeground = false, dataDir = dir.absolutePath)
        val fakeNotifications = FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = FakeModelProvider(listOf(ModelResponse("ok"))),
                io = Dispatchers.IO,
                process = process,
            )
        val createdByNotify = HashSet<Owner>()
        val disposedByNotify = HashSet<Owner>()
        val inspector =
            object : SignalInspector {
                override fun onOwnerCreated(owner: Owner, parent: Owner?) {
                    if (parent === process.owner) createdByNotify += owner
                }

                override fun onOwnerDisposed(owner: Owner) {
                    if (owner in createdByNotify) disposedByNotify += owner
                }
            }
        installSignalInspector(inspector)
        try {
            val notifications =
                RavenNotifications(
                    process = process,
                    outboxFile = File(dir, "outbox.json"),
                    ravens = ravens,
                    ravenReplies = checkNotNull(chat.ravenReplies),
                    conversation = chat.state,
                    store = store,
                    settings = chat.settings,
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
            flush()
            // Active subscribers and owned effects while RavenNotifications is open.
            assertEquals(3, createdByNotify.size, "Expected ravens, settings, and notifier effects")
            assertTrue(subscriberCount(ravens.list) > 0)
            assertTrue(subscriberCount(chat.state.activeConversationId) > 0)
            assertTrue(subscriberCount(fakeNotifications.isDoNotDisturb) > 0)
            assertTrue(subscriberCount(process.isForeground) > 0)

            // Closing RavenNotifications disposes every effect it owns and releases every signal
            // subscriber (and closing RavenReplies releases AgentHost's foreground subscriber).
            notifications.close()
            checkNotNull(chat.ravenReplies).close()

            assertEquals(
                createdByNotify,
                disposedByNotify,
                "Every reactive effect created by RavenNotifications must be disposed on close()",
            )
            assertEquals(0, subscriberCount(ravens.list), "Leaked ravens.list subscriber")
            assertEquals(
                0,
                subscriberCount(chat.state.activeConversationId),
                "Leaked activeConversationId subscriber",
            )
            assertEquals(
                0,
                subscriberCount(fakeNotifications.isDoNotDisturb),
                "Leaked isDoNotDisturb subscriber",
            )
            assertEquals(
                0,
                subscriberCount(process.isForeground),
                "Leaked isForeground subscriber",
            )
        } finally {
            uninstallSignalInspector()
            chat.close()
        }
    }

    // --- Accessibility helpers matching ChatScreenSmokeTest --------------------------------------

    private fun onScreen(app: HeadlessApp, text: String): Rect? =
        visibleBounds(app) { label, _ -> label != null && text in label }

    private fun tap(app: HeadlessApp, r: Rect) =
        app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)

    private fun tapVisible(app: HeadlessApp, text: String) =
        tap(app, checkNotNull(onScreen(app, text)) { "\"$text\" isn't on the visible page" })

    private fun scrollTo(app: HeadlessApp, text: String, maxBottom: Float = 780f) {
        repeat(10) {
            val r = onScreen(app, text)
            if (r != null && r.top / app.density > 80f && r.bottom / app.density < maxBottom) return
            app.drag(200f, 700f, 200f, 260f)
            app.settle()
        }
        error("couldn't scroll \"$text\" into view")
    }

    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    search(childId)?.let { return it }
                }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
