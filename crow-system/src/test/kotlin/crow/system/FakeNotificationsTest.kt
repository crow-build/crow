package crow.system

import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.runtime.reportPermissionResult
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

class FakeNotificationsTest {

    @Test
    fun nonAndroidProcessHostProvidesFakeNotificationsOnSharedClock() {
        TestProcessHost().use { process ->
            val notifications = process.notifications
            val fake = assertIs<FakeNotifications>(notifications)
            assertSame(fake, process.notifications)
            assertSame(process.systemClock, fake.clock)

            fake.channel("messages", "Messages", Importance.High, description = "Agent replies")
            val t0 = fake.clock.nowMillis
            assertTrue(
                fake.post(
                    Notification(
                        id = "raven:1",
                        channel = "messages",
                        title = "Huginn",
                        text = "First",
                    )
                )
            )
            assertEquals(t0, fake.posted["raven:1"]?.postedAtMillis)

            fake.clock.advanceBy(3.minutes)
            assertTrue(
                fake.post(
                    Notification(
                        id = "raven:1",
                        channel = "messages",
                        title = "Huginn",
                        text = "Updated",
                        onlyAlertOnce = true,
                    )
                )
            )
            val updated = fake.posted["raven:1"]!!
            assertEquals("Updated", updated.notification.text)
            assertEquals(t0 + 3.minutes.inWholeMilliseconds, updated.postedAtMillis)
            assertTrue(updated.onlyAlertOnce)
            assertEquals(1, fake.posted.size)

            fake.cancel("raven:1")
            assertNull(fake.posted["raven:1"])
        }
    }

    @Test
    fun channelsAreIdempotentPreserveImportanceAndTrackBlockedStateReactively() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeNotifications>(process.notifications)
            val channelHistory = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ fake.channelEnabled("messages").value }) { v, _ -> channelHistory += v }
            }
            flush()
            assertEquals(listOf(false), channelHistory, "Non-existent channel must report disabled")

            fake.channel("messages", "Messages", Importance.High, description = "Initial")
            flush()
            assertEquals(listOf(false, true), channelHistory)
            assertEquals(Importance.High, fake.channels["messages"]?.importance)

            // Re-creating updates name & description but preserves initial importance (matching
            // Android).
            fake.channel("messages", "Direct Messages", Importance.Low, description = "Updated")
            assertEquals("Direct Messages", fake.channels["messages"]?.name)
            assertEquals("Updated", fake.channels["messages"]?.description)
            assertEquals(Importance.High, fake.channels["messages"]?.importance)

            // Blocking channel updates channelEnabled reactively and blocks posting with a warning.
            val warnings = ArrayList<String>()
            val prevSink = SystemLog.sink
            SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
            try {
                fake.setChannelEnabled("messages", false)
                flush()
                assertEquals(listOf(false, true, false), channelHistory)
                assertFalse(
                    fake.post(
                        Notification(id = "n1", channel = "messages", title = "T", text = "B")
                    )
                )
                assertNull(fake.posted["n1"])
                assertEquals(1, warnings.size)

                // Unblocking restores posting.
                fake.setChannelEnabled("messages", true)
                flush()
                assertEquals(listOf(false, true, false, true), channelHistory)
                assertTrue(
                    fake.post(
                        Notification(id = "n1", channel = "messages", title = "T", text = "B")
                    )
                )

                // Deleting channel flips channelEnabled back to false.
                fake.deleteChannel("messages")
                flush()
                assertEquals(listOf(false, true, false, true, false), channelHistory)
                assertNull(fake.channels["messages"])
            } finally {
                SystemLog.sink = prevSink
            }
        }
    }

    @Test
    fun enabledStateReactsToToggleAndPermissionResultsAndBlocksPosting() {
        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        try {
            TestProcessHost().use { process ->
                val fake = assertIs<FakeNotifications>(process.notifications)
                fake.channel("alerts", "Alerts")
                val enabledHistory = ArrayList<Boolean>()
                val channelHistory = ArrayList<Boolean>()
                runWithOwner(process.owner) {
                    effect({ fake.enabled.value }) { v, _ -> enabledHistory += v }
                    effect({ fake.channelEnabled("alerts").value }) { v, _ -> channelHistory += v }
                }
                flush()
                assertEquals(listOf(true), enabledHistory)
                assertEquals(listOf(true), channelHistory)

                fake.setEnabled(false)
                flush()
                assertEquals(listOf(true, false), enabledHistory)
                assertEquals(listOf(true, false), channelHistory)
                assertFalse(
                    fake.post(
                        Notification(id = "a1", channel = "alerts", title = "Hi", text = "Body")
                    )
                )
                assertTrue(fake.posted.isEmpty())
                assertEquals(1, warnings.size)

                // Runtime permission grant reported via ProcessHost updates enabled immediately.
                process.reportPermissionResult(
                    mapOf("android.permission.POST_NOTIFICATIONS" to PermissionStatus.Granted)
                )
                flush()
                assertEquals(listOf(true, false, true), enabledHistory)
                assertEquals(listOf(true, false, true), channelHistory)
                assertTrue(
                    fake.post(
                        Notification(id = "a1", channel = "alerts", title = "Hi", text = "Body")
                    )
                )
            }
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    fun validatesInputsPayloadSizeAndDebugActionHandlerRegistration() {
        assertFailsWith<IllegalArgumentException> {
            Notification(id = " ", channel = "c", title = "t", text = "b")
        }
        assertFailsWith<IllegalArgumentException> {
            Notification(id = "n", channel = " ", title = "t", text = "b")
        }
        assertFailsWith<IllegalArgumentException> {
            Notification(id = "n", channel = "c", title = "t", text = "b", smallIcon = 0)
        }
        assertFailsWith<IllegalArgumentException> { NotificationAction(label = " ", handler = "h") }
        assertFailsWith<IllegalArgumentException> {
            NotificationAction(label = "Ok", handler = " ")
        }
        assertFailsWith<IllegalArgumentException> { ReplyInput(" ") }
        assertFailsWith<IllegalArgumentException> {
            NotificationStyle.Progress(current = -1, max = 10)
        }
        assertFailsWith<IllegalArgumentException> {
            NotificationStyle.Progress(current = 0, max = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            NotificationAction(
                label = "Big",
                handler = "h",
                payload = "x".repeat(MAX_PAYLOAD_BYTES + 1),
            )
        }

        TestProcessHost(isDebug = true).use { process ->
            val fake = assertIs<FakeNotifications>(process.notifications)
            val notif =
                Notification(
                    id = "n1",
                    channel = "c",
                    title = "T",
                    text = "B",
                    actions =
                        listOf(NotificationAction("Rebook", handler = "rebook", payload = "fl-1")),
                )

            // Debug build fails fast at post() when action handler is unregistered.
            assertFailsWith<IllegalStateException> { fake.post(notif) }

            // Release build skips the call-site check.
            process.setDebug(false)
            assertTrue(fake.post(notif))

            // Duplicate handler registration throws.
            process.setDebug(true)
            fake.onAction("rebook") {}
            assertFailsWith<IllegalArgumentException> { fake.onAction("rebook") {} }
            assertTrue(fake.post(notif))
        }
    }

    @Test
    fun tapDeliversDeepLinkAndAutoCancels() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeNotifications>(process.notifications)
            val listenerUris = ArrayList<String>()
            val unsub = fake.onDeepLink { listenerUris += it }

            fake.post(
                Notification(
                    id = "chat:1",
                    channel = "messages",
                    title = "Huginn",
                    text = "Tap me",
                    onTap = "raven://agent/primary",
                )
            )
            fake.post(
                Notification(
                    id = "plain:1",
                    channel = "messages",
                    title = "Plain",
                    text = "No link",
                )
            )

            assertNull(fake.tap("plain:1"))
            assertTrue(
                "plain:1" in fake.posted,
                "Tapping a notification without onTap should leave it posted",
            )

            assertEquals("raven://agent/primary", fake.tap("chat:1"))
            assertNull(fake.posted["chat:1"], "Tapping a deep-link notification auto-cancels it")
            assertEquals(listOf("raven://agent/primary"), fake.openedDeepLinks)
            assertEquals(listOf("raven://agent/primary"), listenerUris)

            assertFailsWith<IllegalStateException> { fake.tap("chat:1") }
            unsub()
        }
    }

    @Test
    fun actionTapAndInlineReplyClearSpinnerUpdateHistoryRespectHandlerMutationsAndSurviveRestart() =
        runBlocking {
            TestProcessHost().use { process ->
                val fake = assertIs<FakeNotifications>(process.notifications)
                val events = ArrayList<ActionEvent>()
                val count = signal(0)
                val gate = CompletableDeferred<Unit>()

                fake.onAction("rebook") { event ->
                    events += event
                    count.value = count.peek() + 1
                }
                fake.onAction("reply-silent") { event ->
                    events += event
                    gate.await()
                }
                fake.onAction("reply-update") { event ->
                    events += event
                    fake.post(
                        Notification(
                            id = event.notificationId,
                            channel = "messages",
                            title = "Huginn",
                            text = "Replied: ${event.replyText}",
                            style =
                                NotificationStyle.Messaging(
                                    messages =
                                        listOf(
                                            NotificationStyle.Messaging.Message("Huginn", "Hi", 1L),
                                            NotificationStyle.Messaging.Message(
                                                null,
                                                event.replyText!!,
                                                fake.clock.nowMillis,
                                            ),
                                        )
                                ),
                        )
                    )
                }
                fake.onAction("reply-cancel") { event ->
                    events += event
                    fake.cancel(event.notificationId)
                }

                // 1. Plain action tap matched by handler or label.
                fake.post(
                    Notification(
                        id = "flight:1",
                        channel = "alerts",
                        title = "Flight",
                        text = "Moved",
                        actions =
                            listOf(
                                NotificationAction("Rebook", handler = "rebook", payload = "FL-42"),
                                NotificationAction(
                                    "Reply",
                                    handler = "reply-silent",
                                    payload = "p1",
                                    reply = ReplyInput("Message"),
                                ),
                            ),
                    )
                )
                fake.tap("flight:1", "rebook")
                fake.tap("flight:1", "Rebook")
                assertEquals(2, count.peek())
                assertEquals(ActionEvent("flight:1", "rebook", "FL-42", null), events.first())

                // Calling reply on a plain action fails.
                assertFailsWith<IllegalArgumentException> {
                    fake.reply("flight:1", "rebook", "nope")
                }

                // 2. Non-messaging inline reply where handler does NOT post/cancel:
                //    spinner is active while suspended, then clears with onlyAlertOnce=true and
                // remoteInputHistory.
                val deferredReply = async {
                    fake.reply("flight:1", "reply-silent", "Sure, rebook it")
                }
                // Wait until gate is being awaited and spinner is active.
                while (fake.posted["flight:1"]?.replySpinnerActive != true) {
                    kotlinx.coroutines.yield()
                }
                assertTrue(fake.posted["flight:1"]!!.replySpinnerActive)
                fake.clock.advanceBy(1.minutes)
                gate.complete(Unit)
                deferredReply.await()

                val afterSilent = fake.posted["flight:1"]!!
                assertFalse(
                    afterSilent.replySpinnerActive,
                    "Spinner must clear after handler returns",
                )
                assertTrue(
                    afterSilent.onlyAlertOnce,
                    "Automatic spinner clear must set onlyAlertOnce",
                )
                assertEquals(listOf("Sure, rebook it"), afterSilent.remoteInputHistory)
                assertEquals(fake.clock.nowMillis, afterSilent.postedAtMillis)

                // 3. Messaging style where handler updates notification itself: preserves handler's
                // update.
                fake.post(
                    Notification(
                        id = "msg:1",
                        channel = "messages",
                        title = "Huginn",
                        text = "Hi",
                        style =
                            NotificationStyle.Messaging(
                                messages =
                                    listOf(NotificationStyle.Messaging.Message("Huginn", "Hi", 1L))
                            ),
                        actions =
                            listOf(
                                NotificationAction(
                                    "Reply",
                                    handler = "reply-update",
                                    payload = "c1",
                                    reply = ReplyInput("Reply"),
                                )
                            ),
                    )
                )
                fake.reply("msg:1", "Reply", "On my way")
                val afterUpdate = fake.posted["msg:1"]!!
                assertFalse(afterUpdate.replySpinnerActive)
                assertEquals("Replied: On my way", afterUpdate.notification.text)
                assertTrue(afterUpdate.remoteInputHistory.isEmpty())

                // 4. Handler cancels notification: automatic spinner clear must NOT resurrect it.
                fake.post(
                    Notification(
                        id = "cancel:1",
                        channel = "alerts",
                        title = "Done?",
                        text = "Reply to dismiss",
                        actions =
                            listOf(
                                NotificationAction(
                                    "Reply",
                                    handler = "reply-cancel",
                                    reply = ReplyInput("Reason"),
                                )
                            ),
                    )
                )
                fake.reply("cancel:1", "reply-cancel", "Dismiss")
                assertNull(fake.posted["cancel:1"])

                // 5. Messaging style where handler does NOT post/cancel: spinner clears WITHOUT
                // remoteInputHistory.
                fake.onAction("reply-msg-noop") {}
                fake.post(
                    Notification(
                        id = "msg:2",
                        channel = "messages",
                        title = "Muninn",
                        text = "Hello",
                        style =
                            NotificationStyle.Messaging(
                                messages =
                                    listOf(
                                        NotificationStyle.Messaging.Message("Muninn", "Hello", 10L)
                                    )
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
                fake.reply("msg:2", "reply-msg-noop", "Silent reply")
                val afterMsgNoop = fake.posted["msg:2"]!!
                assertFalse(afterMsgNoop.replySpinnerActive)
                assertTrue(afterMsgNoop.onlyAlertOnce)
                assertTrue(
                    afterMsgNoop.remoteInputHistory.isEmpty(),
                    "Messaging style must not populate remoteInputHistory",
                )

                // 6. Process restart: OS notifications survive, new process re-registers handlers
                // and handles reply.
                TestProcessHost().use { restartedProcess ->
                    val restartedFake = fake.simulateProcessRestart(restartedProcess)
                    restartedProcess.put(NotificationsProcessKey, restartedFake)
                    val restartedEvents = ArrayList<ActionEvent>()
                    restartedFake.onAction("reply-silent") { restartedEvents += it }

                    assertTrue("flight:1" in restartedFake.posted)
                    restartedFake.reply("flight:1", "reply-silent", "Second reply after restart")
                    assertEquals(
                        listOf(
                            ActionEvent(
                                "flight:1",
                                "reply-silent",
                                "p1",
                                "Second reply after restart",
                            )
                        ),
                        restartedEvents,
                    )
                    val afterRestartReply = restartedFake.posted["flight:1"]!!
                    assertFalse(afterRestartReply.replySpinnerActive)
                    assertEquals(
                        listOf("Second reply after restart", "Sure, rebook it"),
                        afterRestartReply.remoteInputHistory,
                    )
                }
            }
        }

    @OptIn(SignalInspection::class)
    @Test
    fun ownerDisposalLeavesZeroSubscribers() {
        val process = TestProcessHost()
        val fake = assertIs<FakeNotifications>(process.notifications)
        fake.channel("c", "C")
        val seen = ArrayList<Boolean>()
        runWithOwner(process.owner) {
            effect({ fake.enabled.value && fake.channelEnabled("c").value }) { v, _ -> seen += v }
        }
        flush()
        assertEquals(listOf(true), seen)

        process.close()
        assertEquals(0, subscriberCount(fake.enabled))
        assertEquals(0, subscriberCount(fake.channelEnabled("c")))
    }

    @Test
    fun openActionsUnlockOnlyActionsAndDoNotDisturbSurviveARestart() = runBlocking {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeNotifications>(process.notifications)
            val ran = ArrayList<String>()
            fake.onAction("deny") { ran += "deny" }
            fake.onAction("reply") { ran += "reply:${it.replyText}" }
            fake.channel("c", "C")
            assertTrue(
                fake.post(
                    Notification(
                        id = "apr:a1",
                        channel = "c",
                        title = "Approve?",
                        text = "",
                        style = NotificationStyle.Messaging(emptyList()),
                        actions =
                            listOf(
                                NotificationAction("Review", open = "raven://approval/a1"),
                                NotificationAction("Deny", handler = "deny", requireUnlocked = true),
                                NotificationAction(
                                    "Reply",
                                    handler = "reply",
                                    reply = ReplyInput("Message"),
                                    requireUnlocked = true,
                                ),
                            ),
                    )
                )
            )

            val opened = ArrayList<String>()
            fake.onDeepLink { opened += it }
            fake.tap("apr:a1", "Review")
            assertEquals(listOf("raven://approval/a1"), opened)
            assertEquals(listOf("raven://approval/a1"), fake.openedDeepLinks)
            assertTrue("apr:a1" in fake.posted, "an action that opens the app doesn't dismiss it")

            fake.setDeviceLocked(true)
            fake.tap("apr:a1", "Deny")
            fake.reply("apr:a1", "Reply", "yes")
            assertEquals(emptyList(), ran)
            assertEquals(listOf("deny", "reply"), fake.lockedRefusals.map { it.handler })
            assertFalse(fake.posted.getValue("apr:a1").replySpinnerActive)

            fake.setDeviceLocked(false)
            fake.tap("apr:a1", "Deny")
            fake.reply("apr:a1", "Reply", "yes")
            assertEquals(listOf("deny", "reply:yes"), ran)

            val dnd = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ fake.isDoNotDisturb.value }) { v, _ -> dnd += v }
            }
            flush()
            fake.setDoNotDisturb(true)
            flush()
            assertEquals(listOf(false, true), dnd)
            TestProcessHost().use { restarted ->
                assertTrue(fake.simulateProcessRestart(restarted).isDoNotDisturb.value)
            }
        }
    }
}
