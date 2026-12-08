@file:OptIn(crow.signals.SignalInspection::class)

package crow.agent.android

import crow.agent.AgentOutbox
import crow.agent.OutboxItem
import crow.agent.OutboxKind
import crow.agent.OutboxPolicy
import crow.agent.QuietHours
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.system.FakeNotifications
import crow.system.FakeShortcuts
import crow.system.FakeWork
import crow.system.Importance
import crow.system.NotificationStyle
import crow.system.Shortcut
import crow.system.ShortcutPerson
import crow.system.ShortcutTarget
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.notifications
import crow.system.shortcuts
import crow.system.work
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** The notifier's default durable-wake name ([AgentNotificationNames.outboxWork]). */
private const val OUTBOX_WORK = "crow.agent.outbox"

class AgentNotifierTest {

    private class Rig(
        policy: OutboxPolicy = OutboxPolicy(),
        foreground: Boolean = false,
        useWorkClock: Boolean = false,
        minuteOfDay: () -> Int = { 12 * 60 },
        shortcutId: (agentId: String) -> String? = { null },
        shortcutDisabledMessage: String = "Agent deleted",
    ) : AutoCloseable {
        val process = TestProcessHost(initialForeground = foreground)
        val fake = process.notifications as FakeNotifications
        val fakeWork = process.work as FakeWork
        val viewing = signal<String?>(null)
        val replies = ConcurrentLinkedQueue<Pair<String, String>>()
        val denies = ConcurrentLinkedQueue<Pair<String, String>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val outbox = AgentOutbox(Files.createTempDirectory("notifier").toFile().resolve("outbox.json")) { policy }
        val notifier =
            AgentNotifier(
                process = process,
                outbox = outbox,
                names =
                    AgentNotificationNames(
                        agentLink = { "raven://agent/$it" },
                        approvalLink = { agent, approval -> "raven://agent/$agent/approval/$approval" },
                        shortcutId = shortcutId,
                        shortcutDisabledMessage = shortcutDisabledMessage,
                    ),
                viewingAgentId = viewing,
                onReply = { agent, text -> replies += agent to text },
                onDeny = { agent, approval -> denies += agent to approval },
                scope = scope,
                io = Dispatchers.Unconfined,
                clock = if (useWorkClock) { { fakeWork.clock.nowMillis } } else System::currentTimeMillis,
                minuteOfDay = minuteOfDay,
            )

        init {
            notifier.syncChannel("huginn", "Huginn", primary = true)
        }

        fun message(key: String, proactive: Boolean = true, text: String = "hello") =
            OutboxItem(key, "huginn", OutboxKind.Message, "Huginn", text, 1L, proactive)

        override fun close() {
            scope.cancel()
            process.close()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline) { "condition not met" }
            Thread.sleep(2)
        }
    }

    @Test
    fun aReplyIsOneConversationNotificationWithAnUnlockOnlyInlineReply() =
        Rig().use { rig ->
            rig.notifier.enqueue(rig.message("msg:r1", proactive = false, text = "Done: booked."))
            val posted = rig.fake.posted.getValue("conversation:huginn").notification
            assertEquals("agent:huginn", posted.channel)
            assertEquals("raven://agent/huginn", posted.onTap)
            val style = assertIs<NotificationStyle.Messaging>(posted.style)
            assertEquals(listOf("Huginn" to "Done: booked."), style.messages.map { it.sender to it.text })
            val reply = posted.actions.single()
            assertTrue(reply.requireUnlocked)
            assertEquals("huginn", reply.payload)
        }

    @Test
    fun anInlineReplyReachesTheAgentAndJoinsTheConversation() = runBlocking {
        Rig().use { rig ->
            rig.notifier.enqueue(rig.message("msg:r1", proactive = false, text = "Want me to book it?"))
            rig.fake.reply("conversation:huginn", "Reply", "yes please")
            assertEquals(listOf("huginn" to "yes please"), rig.replies.toList())
            val after = rig.fake.posted.getValue("conversation:huginn")
            assertFalse(after.replySpinnerActive)
            val style = assertIs<NotificationStyle.Messaging>(after.notification.style)
            assertEquals(null to "yes please", style.messages.last().let { it.sender to it.text })

            rig.fake.setDeviceLocked(true)
            rig.fake.reply("conversation:huginn", "Reply", "from the lock screen")
            assertEquals(1, rig.replies.size, "a locked phone can't answer for its owner")
        }
    }

    @Test
    fun anApprovalOffersReviewAndDenyButNeverAllow() = runBlocking {
        Rig().use { rig ->
            rig.notifier.enqueue(
                OutboxItem(AgentNotifier.approvalKey("huginn", "a1"), "huginn", OutboxKind.Approval, "Huginn", "Edit notes.md?", 1L, true)
            )
            val posted = rig.fake.posted.getValue(AgentNotifier.approvalKey("huginn", "a1")).notification
            assertEquals(listOf("Review", "Deny"), posted.actions.map { it.label })
            assertEquals("raven://agent/huginn/approval/a1", posted.actions[0].open)
            assertTrue(posted.actions[1].requireUnlocked)

            rig.fake.tap(AgentNotifier.approvalKey("huginn", "a1"), "Review")
            assertEquals(listOf("raven://agent/huginn/approval/a1"), rig.fake.openedDeepLinks)

            rig.fake.setDeviceLocked(true)
            rig.fake.tap(AgentNotifier.approvalKey("huginn", "a1"), "Deny")
            assertTrue(rig.denies.isEmpty())
            rig.fake.setDeviceLocked(false)
            rig.fake.tap(AgentNotifier.approvalKey("huginn", "a1"), "Deny")
            assertEquals(listOf("huginn" to "a1"), rig.denies.toList())
            awaitCondition { AgentNotifier.approvalKey("huginn", "a1") !in rig.fake.posted }
            assertTrue(rig.outbox.shown.isEmpty())
        }
    }

    @Test
    fun doNotDisturbHoldsProactiveMessagesUntilItEnds() =
        Rig().use { rig ->
            rig.fake.setDoNotDisturb(true)
            flush()
            rig.notifier.enqueue(rig.message("msg:p1"))
            assertNull(rig.fake.posted["conversation:huginn"])
            rig.fake.setDoNotDisturb(false)
            awaitCondition { "conversation:huginn" in rig.fake.posted }
        }

    @Test
    fun theAgentOnScreenCountsAsSeenOnlyWhileTheAppIsInFront() =
        Rig().use { rig ->
            rig.notifier.enqueue(rig.message("msg:p1"))
            assertTrue("conversation:huginn" in rig.fake.posted)
            rig.viewing.value = "huginn"
            flush()
            assertTrue("conversation:huginn" in rig.fake.posted, "the app is in the background")
            rig.process.setForeground(true)
            awaitCondition { "conversation:huginn" !in rig.fake.posted }
            rig.notifier.enqueue(rig.message("msg:p2", proactive = false))
            assertNull(rig.fake.posted["conversation:huginn"], "seen on screen: no notification")
        }

    @Test
    fun aHeldBurstGoesOutWhenThePacingGapEnds() =
        Rig(OutboxPolicy(minIntervalMillis = 300)).use { rig ->
            rig.notifier.enqueue(rig.message("msg:p1", text = "one"))
            rig.notifier.enqueue(rig.message("msg:p2", text = "two"))
            rig.notifier.enqueue(rig.message("msg:p3", text = "three"))
            val first = assertIs<NotificationStyle.Messaging>(rig.fake.posted.getValue("conversation:huginn").notification.style)
            assertEquals(listOf("one"), first.messages.map { it.text })
            awaitCondition {
                (rig.fake.posted["conversation:huginn"]?.notification?.style as? NotificationStyle.Messaging)
                    ?.messages?.size == 3
            }
        }

    @Test
    fun theFirstAgentIsAudibleNewOnesStartQuietAndDeletingCleansUp() =
        Rig().use { rig ->
            rig.notifier.syncChannel("muninn", "Muninn", primary = false)
            assertEquals(Importance.Default, rig.fake.channels.getValue("agent:huginn").importance)
            assertEquals(Importance.Low, rig.fake.channels.getValue("agent:muninn").importance)
            rig.notifier.enqueue(rig.message("msg:r1", proactive = false))
            rig.notifier.deleteAgent("huginn")
            assertNull(rig.fake.channels["agent:huginn"])
            assertNull(rig.fake.posted["conversation:huginn"])
            assertTrue(rig.outbox.shown.isEmpty())
        }

    @Test
    fun aDenyPayloadSurvivesAnyIds() {
        val target = AgentNotifier.DenyTarget("a/\"b\" c", "x\ny")
        assertEquals(target, AgentNotifier.DenyTarget.decode(target.encode()))
        assertNull(AgentNotifier.DenyTarget.decode("not json"))
    }

    @Test
    fun closeReleasesSignalSubscribers() =
        Rig().use { rig ->
            assertEquals(1, subscriberCount(rig.viewing))
            assertEquals(1, subscriberCount(rig.fake.isDoNotDisturb))
            assertEquals(1, subscriberCount(rig.process.isForeground))
            rig.notifier.close()
            assertEquals(0, subscriberCount(rig.viewing))
            assertEquals(0, subscriberCount(rig.fake.isDoNotDisturb))
            assertEquals(0, subscriberCount(rig.process.isForeground))
        }

    @Test
    fun scopedApprovalKeysKeepPerAgentApprovalsIndependent() = runBlocking {
        Rig().use { rig ->
            rig.notifier.syncChannel("muninn", "Muninn", primary = false)
            rig.notifier.enqueue(
                OutboxItem("apr:huginn:a1", "huginn", OutboxKind.Approval, "Huginn", "Save a?", 1L, true)
            )
            rig.notifier.enqueue(
                OutboxItem("apr:muninn:a1", "muninn", OutboxKind.Approval, "Muninn", "Save b?", 2L, true)
            )
            val huginnNotif = rig.fake.posted.getValue("apr:huginn:a1").notification
            val muninnNotif = rig.fake.posted.getValue("apr:muninn:a1").notification
            assertEquals("raven://agent/huginn/approval/a1", huginnNotif.onTap)
            assertEquals("raven://agent/muninn/approval/a1", muninnNotif.onTap)

            rig.fake.tap("apr:muninn:a1", "Deny")
            assertEquals(listOf("muninn" to "a1"), rig.denies.toList())
            awaitCondition { "apr:muninn:a1" !in rig.fake.posted }
            assertTrue("apr:huginn:a1" in rig.fake.posted)
        }
    }

    @Test
    fun aBiometricApprovalNotesItInTheBodyAndStillOnlyOffersReviewAndDeny() =
        Rig().use { rig ->
            val bioKey = AgentNotifier.approvalKey("huginn", "bio1")
            val plainKey = AgentNotifier.approvalKey("huginn", "plain1")
            rig.notifier.enqueue(
                OutboxItem(
                    key = bioKey,
                    agentId = "huginn",
                    kind = OutboxKind.Approval,
                    title = "Huginn",
                    text = "Pay $24.00?",
                    createdAtMillis = 1L,
                    proactive = false,
                    requiresBiometrics = true,
                )
            )
            rig.notifier.enqueue(
                OutboxItem(
                    key = plainKey,
                    agentId = "huginn",
                    kind = OutboxKind.Approval,
                    title = "Huginn",
                    text = "Save note?",
                    createdAtMillis = 2L,
                    proactive = false,
                    requiresBiometrics = false,
                )
            )

            val bio = rig.fake.posted.getValue(bioKey).notification
            assertEquals(listOf("Review", "Deny"), bio.actions.map { it.label })
            assertEquals("Pay $24.00?\nBiometric confirmation required in app.", bio.text)

            val plain = rig.fake.posted.getValue(plainKey).notification
            assertEquals("Save note?", plain.text)
        }

    @Test
    fun heldOutboxItemSchedulesDurableWorkWakeAndCancelsWhenCleared() =
        Rig(
            policy = OutboxPolicy(minIntervalMillis = 5 * 60_000L),
            useWorkClock = true,
        ).use { rig ->
            rig.notifier.enqueue(rig.message("msg:p1", text = "first"))
            assertEquals(WorkStatus.Idle, rig.fakeWork.status(OUTBOX_WORK).peek())
            assertTrue(rig.fakeWork.pendingWork.none { it.name == OUTBOX_WORK })

            // Second message inside the 5-minute pacing gap schedules the durable outbox wake.
            rig.fakeWork.clock.advanceBy(1.minutes)
            rig.notifier.enqueue(rig.message("msg:p2", text = "second"))
            assertEquals(WorkStatus.Scheduled, rig.fakeWork.status(OUTBOX_WORK).peek())
            val scheduled =
                rig.fakeWork.pendingWork.single { it.name == OUTBOX_WORK }
            assertEquals(OUTBOX_WORK, scheduled.handler)
            assertEquals(WorkSchedule.Once(delay = 4.minutes), scheduled.schedule)

            // Opening the agent clears pending items and cancels the durable wake.
            rig.viewing.value = "huginn"
            rig.process.setForeground(true)
            awaitCondition {
                rig.fakeWork.status(OUTBOX_WORK).peek() == WorkStatus.Idle
            }
            assertTrue(rig.fakeWork.pendingWork.none { it.name == OUTBOX_WORK })
        }

    @Test
    fun durableOutboxWorkWakePostsHeldMessageEvenWhenInProcessTimerHasNotFired() =
        Rig(
            policy = OutboxPolicy(minIntervalMillis = 5 * 60_000L),
            useWorkClock = true,
        ).use { rig ->
            rig.notifier.enqueue(rig.message("msg:p1", text = "first"))
            rig.notifier.enqueue(rig.message("msg:p2", text = "second"))
            val before =
                assertIs<NotificationStyle.Messaging>(
                    rig.fake.posted.getValue("conversation:huginn").notification.style
                )
            assertEquals(listOf("first"), before.messages.map { it.text })
            assertEquals(WorkStatus.Scheduled, rig.fakeWork.status(OUTBOX_WORK).peek())

            // Advance the WorkScheduler clock (in-process delay(5m) stays asleep): durable wake fires.
            rig.fakeWork.advanceBy(5.minutes)
            awaitCondition {
                (rig.fake.posted["conversation:huginn"]?.notification?.style as? NotificationStyle.Messaging)
                    ?.messages?.size == 2
            }
            val after =
                assertIs<NotificationStyle.Messaging>(
                    rig.fake.posted.getValue("conversation:huginn").notification.style
                )
            assertEquals(listOf("first", "second"), after.messages.map { it.text })
            assertEquals(WorkStatus.Idle, rig.fakeWork.status(OUTBOX_WORK).peek())
        }

    @Test
    fun proactiveApprovalPostsImmediatelyInsidePacingGapWithoutSchedulingWork() =
        Rig(
            policy = OutboxPolicy(minIntervalMillis = 5 * 60_000L),
            useWorkClock = true,
        ).use { rig ->
            rig.notifier.enqueue(rig.message("msg:p1", text = "first"))
            rig.fakeWork.clock.advanceBy(1.minutes)
            val approvalKey = AgentNotifier.approvalKey("huginn", "a1")
            rig.notifier.enqueue(
                OutboxItem(approvalKey, "huginn", OutboxKind.Approval, "Huginn", "Run sh?", 60_000L, true)
            )
            assertTrue(approvalKey in rig.fake.posted, "approval must bypass pacing gap")
            assertEquals(WorkStatus.Idle, rig.fakeWork.status(OUTBOX_WORK).peek())
        }

    @Test
    fun approvalHeldForQuietHoursSchedulesDurableWakeAndCancelsWhenResolved() =
        Rig(
            policy = OutboxPolicy(quietHours = QuietHours(22 * 60, 7 * 60)),
            useWorkClock = true,
            minuteOfDay = { 23 * 60 },
        ).use { rig ->
            val approvalKey = AgentNotifier.approvalKey("huginn", "q1")
            rig.notifier.enqueue(
                OutboxItem(approvalKey, "huginn", OutboxKind.Approval, "Huginn", "Run sh?", 1L, true)
            )
            assertNull(rig.fake.posted[approvalKey], "approval must obey quiet hours")
            assertEquals(WorkStatus.Scheduled, rig.fakeWork.status(OUTBOX_WORK).peek())
            val scheduled =
                rig.fakeWork.pendingWork.single { it.name == OUTBOX_WORK }
            assertEquals(WorkSchedule.Once(delay = 8.hours), scheduled.schedule)

            rig.notifier.resolve(approvalKey)
            awaitCondition {
                rig.fakeWork.status(OUTBOX_WORK).peek() == WorkStatus.Idle
            }
            assertTrue(rig.fakeWork.pendingWork.none { it.name == OUTBOX_WORK })
        }

    @Test
    fun conversationNotificationCarriesShortcutIdAndPreservesItAfterInlineReply() = runBlocking {
        Rig(shortcutId = { "raven:$it" }).use { rig ->
            rig.notifier.enqueue(rig.message("msg:r1", proactive = false, text = "Ready."))
            val posted = rig.fake.posted.getValue("conversation:huginn").notification
            assertEquals("raven:huginn", posted.shortcutId)

            rig.fake.reply("conversation:huginn", "Reply", "Thanks")
            val afterReply = rig.fake.posted.getValue("conversation:huginn").notification
            assertEquals("raven:huginn", afterReply.shortcutId)

            // Approval notifications use BigTextStyle, not MessagingStyle, so shortcutId stays null.
            val approvalKey = AgentNotifier.approvalKey("huginn", "a1")
            rig.notifier.enqueue(
                OutboxItem(approvalKey, "huginn", OutboxKind.Approval, "Huginn", "Run sh?", 2L, false)
            )
            assertNull(rig.fake.posted.getValue(approvalKey).notification.shortcutId)
        }
    }

    @Test
    fun deleteAgentRemovesLongLivedShortcutAndDisablesPinnedCopyWithMessage() =
        Rig(
            shortcutId = { "raven:$it" },
            shortcutDisabledMessage = "Raven deleted",
        ).use { rig ->
            val fakeShortcuts = rig.process.shortcuts as FakeShortcuts
            val huginnShortcut =
                Shortcut(
                    id = "raven:huginn",
                    shortLabel = "Huginn",
                    target = ShortcutTarget.Uri("raven://agent/huginn"),
                    longLived = true,
                    persons = listOf(ShortcutPerson(name = "Huginn", key = "raven:huginn", isBot = true)),
                    locusId = "raven:huginn",
                )
            val muninnShortcut =
                Shortcut(
                    id = "raven:muninn",
                    shortLabel = "Muninn",
                    target = ShortcutTarget.Uri("raven://agent/muninn"),
                    longLived = true,
                    persons = listOf(ShortcutPerson(name = "Muninn", key = "raven:muninn", isBot = true)),
                    locusId = "raven:muninn",
                )
            fakeShortcuts.pushDynamic(huginnShortcut)
            fakeShortcuts.pushDynamic(muninnShortcut)

            // Unpinned agent deletion removes dynamic and cached long-lived shortcut without disabling.
            rig.notifier.deleteAgent("huginn")
            assertTrue(fakeShortcuts.dynamicShortcuts.none { it.id == "raven:huginn" })
            assertNull(fakeShortcuts.longLivedShortcuts["raven:huginn"])
            assertNull(fakeShortcuts.disabledShortcuts["raven:huginn"])
            // Other agent's shortcut remains untouched.
            assertTrue(fakeShortcuts.dynamicShortcuts.any { it.id == "raven:muninn" })
            assertEquals(muninnShortcut, fakeShortcuts.longLivedShortcuts["raven:muninn"])

            // Pinned agent deletion removes dynamic + long-lived AND disables the pinned copy.
            fakeShortcuts.requestPin(muninnShortcut)
            assertTrue(fakeShortcuts.confirmPin("raven:muninn"))
            rig.notifier.deleteAgent("muninn")
            assertTrue(fakeShortcuts.dynamicShortcuts.none { it.id == "raven:muninn" })
            assertNull(fakeShortcuts.longLivedShortcuts["raven:muninn"])
            assertEquals("Raven deleted", fakeShortcuts.disabledShortcuts["raven:muninn"])
            assertNull(fakeShortcuts.tap("raven:muninn"))
        }
}
