package crow.system

import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.runtime.TestProcessHost
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

class FakeForegroundTest {

    @AfterTest
    fun tearDown() {
        SystemLog.sink = null
    }

    private fun sampleNotification(
        id: String = "job:sync",
        title: String = "Syncing",
        text: String = "Starting...",
        style: NotificationStyle = NotificationStyle.Progress(current = 0, max = 100),
    ): Notification =
        Notification(
            id = id,
            channel = "work",
            title = title,
            text = text,
            style = style,
        )

    @Test
    fun autoInstallsOnNonAndroidProcessHostSharesClockAndUpdatesTextAndProgress() {
        TestProcessHost().use { process ->
            val fg = assertIs<FakeForeground>(process.foreground)
            val alarms = assertIs<FakeAlarms>(process.alarms)
            val notifications = assertIs<FakeNotifications>(process.notifications)
            assertSame(notifications.clock, fg.clock, "FakeForeground must share TestSystemClock")
            assertEquals(fg.clock.nowMillis, alarms.let { process.systemClock.nowMillis })

            val states = ArrayList<ForegroundState>()
            val gate = CompletableDeferred<Unit>()

            val started =
                assertIs<ForegroundStart.Started>(
                    process.foreground.start(
                        type = ForegroundType.DataSync,
                        notification =
                            sampleNotification(
                                style =
                                    NotificationStyle.Progress(
                                        current = 0,
                                        max = 50,
                                        indeterminate = true,
                                    )
                            ),
                        stoppable = true,
                    ) { task ->
                        task.update(text = "Page 25 of 50", progress = 25)
                        gate.await()
                        task.update(text = "Finishing")
                    }
                )

            runWithOwner(process.owner) {
                effect({ started.handle.result.value }) { state, _ -> states += state }
            }
            flush()
            assertEquals(ForegroundState.Running, started.handle.result.value)

            val live = assertNotNull(fg.notificationFor("job:sync"))
            assertEquals("Page 25 of 50", live.text)
            assertEquals(
                NotificationStyle.Progress(current = 25, max = 50, indeterminate = false),
                live.style,
                "update(progress) must preserve existing max and clear indeterminate",
            )
            assertTrue(live.onlyAlertOnce, "update() must set onlyAlertOnce = true")
            assertEquals(live, fg.primaryNotification)
            assertEquals(1, fg.activeTasks.size)
            assertTrue(fg.activeTasks.single().isPrimary)

            gate.complete(Unit)
            flush()

            assertEquals(ForegroundState.Done, started.handle.result.value)
            assertEquals(listOf(ForegroundState.Running, ForegroundState.Done), states)
            assertTrue(fg.activeTasks.isEmpty())
            assertNull(fg.primaryNotification)
            assertNull(fg.notificationFor("job:sync"))
            assertEquals("Finishing", fg.lastNotificationFor("job:sync")?.text)
        }
    }

    @Test
    fun notAllowedReturnsValueWithoutThrowingAndWorksWithRun() {
        TestProcessHost().use { process ->
            val fg = assertIs<FakeForeground>(process.foreground)
            fg.setStartAllowed(false)

            var ran = false
            val start =
                process.foreground.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(),
                ) {
                    ran = true
                }
            assertEquals(ForegroundStart.NotAllowed, start)
            assertFalse(ran)

            var runResult: ForegroundResult? = null
            process.systemScope.launch {
                runResult =
                    process.foreground.run(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(),
                    ) {
                        ran = true
                    }
            }
            flush()
            assertEquals(ForegroundResult.NotAllowed, runResult)
            assertFalse(ran)
        }
    }

    @Test
    fun runAwaitsCompletionCancellingCallerCancelsTaskAndUserStopReturnsCancelled() {
        TestProcessHost().use { process ->
            val fg = assertIs<FakeForeground>(process.foreground)

            // 1. Normal completion through run(...)
            var doneResult: ForegroundResult? = null
            process.systemScope.launch {
                doneResult =
                    process.foreground.run(
                        type = ForegroundType.SpecialUse,
                        notification =
                            sampleNotification(id = "job:done", style = NotificationStyle.Default),
                    ) { task ->
                        task.update(text = "Almost there", progress = 80)
                    }
            }
            flush()
            assertEquals(ForegroundResult.Done, doneResult)
            assertEquals(
                NotificationStyle.Progress(current = 80, max = 100, indeterminate = false),
                fg.lastNotificationFor("job:done")?.style,
            )

            // 2. Cancelling caller cancels the foreground task cleanly.
            var entered = false
            var taskCancelled = false
            var callerCancelled = false
            val caller =
                process.systemScope.launch {
                    try {
                        process.foreground.run(
                            type = ForegroundType.DataSync,
                            notification = sampleNotification(id = "job:caller-cancel"),
                        ) {
                            entered = true
                            try {
                                awaitCancellation()
                            } finally {
                                taskCancelled = true
                            }
                        }
                    } catch (ce: CancellationException) {
                        callerCancelled = true
                        throw ce
                    }
                }
            flush()
            assertTrue(entered)
            assertEquals(1, fg.activeTasks.size)

            caller.cancel()
            flush()
            assertTrue(callerCancelled)
            assertTrue(taskCancelled, "Cancelling run() caller must cancel the task coroutine")
            assertTrue(
                fg.activeTasks.isEmpty(),
                "Cancelling run() caller must stop the foreground task",
            )

            // 3. User tapping Stop returns ForegroundResult.Cancelled without cancelling caller.
            var stopEntered = false
            var stopResult: ForegroundResult? = null
            process.systemScope.launch {
                stopResult =
                    process.foreground.run(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:stoppable"),
                        stoppable = true,
                    ) {
                        stopEntered = true
                        awaitCancellation()
                    }
            }
            flush()
            assertTrue(stopEntered)
            assertTrue(fg.stopByUser("job:stoppable"))
            flush()
            assertEquals(ForegroundResult.Cancelled, stopResult)
            assertTrue(fg.activeTasks.isEmpty())

            // 4. Non-stoppable task rejects stopByUser.
            val nonStopStart =
                assertIs<ForegroundStart.Started>(
                    process.foreground.start(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:nonstop"),
                        stoppable = false,
                    ) {
                        awaitCancellation()
                    }
                )
            flush()
            assertFailsWith<IllegalStateException> { fg.stopByUser("job:nonstop") }
            nonStopStart.handle.cancel()
            flush()
            assertEquals(ForegroundState.Cancelled, nonStopStart.handle.result.value)
        }
    }

    @Test
    fun timeOutTransitionsMatchingTasksToTimedOutAndPromotesRemainingPrimary() {
        TestProcessHost().use { process ->
            val fg = assertIs<FakeForeground>(process.foreground)

            val s1 =
                assertIs<ForegroundStart.Started>(
                    process.foreground.start(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:sync", text = "Syncing"),
                    ) {
                        awaitCancellation()
                    }
                )
            val s2 =
                assertIs<ForegroundStart.Started>(
                    process.foreground.start(
                        type = ForegroundType.SpecialUse,
                        notification = sampleNotification(id = "job:special", text = "Special"),
                    ) {
                        awaitCancellation()
                    }
                )
            flush()

            assertEquals("job:sync", fg.primaryNotification?.id)
            assertEquals(listOf(true, false), fg.activeTasks.map { it.isPrimary })

            // Time out only DataSync: SpecialUse stays running and is promoted to primary!
            assertEquals(1, fg.timeOut(ForegroundType.DataSync))
            flush()
            assertEquals(ForegroundState.TimedOut, s1.handle.result.value)
            assertEquals(ForegroundState.Running, s2.handle.result.value)
            assertEquals("job:special", fg.primaryNotification?.id)
            assertEquals(listOf(true), fg.activeTasks.map { it.isPrimary })

            // Time out all remaining tasks (API 34 style)
            assertEquals(1, fg.timeOutAll())
            flush()
            assertEquals(ForegroundState.TimedOut, s2.handle.result.value)
            assertTrue(fg.activeTasks.isEmpty())
        }
    }

    @Test
    fun respectsAlarmForegroundEligibilityAndIgnoresNotificationsDisabled() {
        TestProcessHost().use { process ->
            val fg = assertIs<FakeForeground>(process.foreground)
            val alarms = assertIs<FakeAlarms>(process.alarms)
            val notifications = assertIs<FakeNotifications>(process.notifications)

            // Foreground work must run even when notifications are completely disabled.
            notifications.setEnabled(false)
            assertFalse(notifications.enabled.value)
            var doneWithNotifsOff: ForegroundResult? = null
            process.systemScope.launch {
                doneWithNotifsOff =
                    process.foreground.run(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:no-notif"),
                    ) { task ->
                        task.update(text = "Still running")
                    }
            }
            flush()
            assertEquals(ForegroundResult.Done, doneWithNotifsOff)
            assertEquals("Still running", fg.lastNotificationFor("job:no-notif")?.text)

            // Exact vs inexact alarm eligibility via S4's AlarmForegroundEligibility bridge.
            val results = ArrayList<Pair<String, Boolean>>()
            alarms.register("wake") { payload ->
                val start =
                    process.foreground.start(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:$payload"),
                    ) {
                        /* quick */
                    }
                results += payload to (start is ForegroundStart.Started)
            }

            // 1. Live exact alarm -> allowed!
            alarms.setExactAllowed(true)
            alarms.set(
                Alarm(
                    name = "exact-1",
                    handler = "wake",
                    payload = "exact",
                    at = Instant.ofEpochMilli(fg.clock.nowMillis + 5_000L),
                )
            )
            alarms.advanceBy(5.seconds)
            flush()

            // 2. Inexact alarm -> NotAllowed!
            alarms.setExactAllowed(false)
            alarms.set(
                Alarm(
                    name = "inexact-1",
                    handler = "wake",
                    payload = "inexact",
                    at = Instant.ofEpochMilli(fg.clock.nowMillis + 5_000L),
                )
            )
            alarms.advanceBy(5.seconds)
            flush()

            assertEquals(listOf("exact" to true, "inexact" to false), results)
        }
    }

    @Test
    fun undeclaredTypeThrowsAtOnceNegativeProgressThrowsAndOwnerDisposeCancelsActiveTasks() {
        val process = TestProcessHost()
        val fg = assertIs<FakeForeground>(process.foreground)
        fg.setDeclaredTypes(setOf(ForegroundType.DataSync))

        assertFailsWith<IllegalStateException> {
            process.foreground.start(
                type = ForegroundType.SpecialUse,
                notification = sampleNotification(),
            ) {}
        }
        assertFailsWith<IllegalStateException> {
            process.foreground.start(
                type = ForegroundType.MediaProcessing,
                notification = sampleNotification(),
            ) {}
        }

        // Negative progress throws IllegalArgumentException.
        assertFailsWith<IllegalArgumentException> {
            applyForegroundUpdate(sampleNotification(), text = null, progress = -1)
        }

        // Uncaught exception inside block is logged and transitions cleanly to Done without
        // crashing scope.
        val logs = ArrayList<String>()
        SystemLog.sink = { level, _, msg, _ -> logs += "$level:$msg" }
        var failedResult: ForegroundResult? = null
        process.systemScope.launch {
            failedResult =
                process.foreground.run(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:boom"),
                ) {
                    error("simulated failure")
                }
        }
        flush()
        assertEquals(ForegroundResult.Done, failedResult)
        assertTrue(logs.any { it.startsWith("E:") && "job:boom" in it })

        // Owner disposal cancels running foreground tasks with Cancelled.
        var entered = false
        val started =
            assertIs<ForegroundStart.Started>(
                process.foreground.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:dispose"),
                ) {
                    entered = true
                    awaitCancellation()
                }
            )
        flush()
        assertTrue(entered)
        process.close()
        assertEquals(ForegroundState.Cancelled, started.handle.result.value)
        assertTrue(fg.activeTasks.isEmpty())
    }
}
