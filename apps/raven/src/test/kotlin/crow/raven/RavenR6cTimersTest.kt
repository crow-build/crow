@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentClock
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentTimer
import crow.agent.FakeModelProvider
import crow.agent.FileTimerStore
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.TimerSchedule
import crow.agent.TimerStatus
import crow.agent.android.AndroidTimerScheduler
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.raven.settings.SettingsPage
import crow.raven.timers.RavenTimers
import crow.raven.timers.TimerFormatting
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.AlarmsProcessKey
import crow.system.FakeAlarms
import crow.system.FakePermissions
import crow.system.FakePower
import crow.system.FakeWork
import crow.system.PermissionsProcessKey
import crow.system.PowerProcessKey
import crow.system.SpecialAccess
import crow.system.WorkProcessKey
import crow.system.WorkStatus
import crow.system.alarms
import crow.system.power
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric & headless UI tests for Raven R6c timers (`RAVEN-R6.md` §4):
 * - Scripted `set_timer` lands in `FileTimerStore`, arms OS schedule, and renders in `TimersSheet`
 *   (label, local zone next time, repeat interval, exact/flexible, paused-after-failures state).
 * - One-tap Cancel in `TimersSheet` removes the timer, cancels its OS alarm/work, and shows the
 *   empty state when none remain.
 * - Alarm-fired `InboxEvent.TimerFired` wake renders `"Timer · <label>"` above the reply text and
 *   survives reopening (codec field 16).
 * - Deleting a raven (`deleteRaven`) cancels its timers and OS schedules before the folder goes.
 * - Cold background start (`createRavenGraph`) eagerly initializes `RavenTimers` and runs
 *   `rearmAll()`.
 * - Settings `"Exact alarms"` row appears only when `exactAllowed` is `false` and opens
 *   `SpecialAccess.ExactAlarms`.
 * - Closing `RavenTimers` and unmounting UI releases every signal subscriber (`subscriberCount`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenR6cTimersTest {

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

    private class GraphHarness(
        val process: TestProcessHost,
        val fakeAlarms: FakeAlarms,
        val fakeWork: FakeWork,
        val fakePermissions: FakePermissions,
        val fakePower: FakePower,
        val store: ReactiveStore,
        val ravens: Ravens,
        val timerStore: FileTimerStore,
        val graph: RavenGraph,
        val mediaDir: File,
    ) : AutoCloseable {
        val primaryId: String = checkNotNull(ravens.primary()).id
        val primaryConversationId: String = Ravens.conversationId(primaryId)

        override fun close() {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
    }

    private fun createHarness(
        provider: FakeModelProvider,
        exactAllowed: Boolean = true,
        root: File = tempDir("r6c-ravens"),
    ): GraphHarness {
        val process = TestProcessHost()
        val fakeWork = FakeWork(process)
        val fakeAlarms = FakeAlarms(process, initialExactAllowed = exactAllowed)
        val fakePermissions = FakePermissions(process)
        val fakePower = FakePower()
        process.put(WorkProcessKey, fakeWork)
        process.put(AlarmsProcessKey, fakeAlarms)
        process.put(PermissionsProcessKey, fakePermissions)
        process.put(PowerProcessKey, fakePower)

        val clock =
            object : AgentClock {
                override fun nowMillis(): Long = fakeWork.clock.nowMillis
            }
        val store = ReactiveStore(InMemoryStoreBackend())
        val repository = ConversationRepository(store)
        val settings = ChatSettings(store, BackendMode.Fake)
        val keys = ChatKeys(InMemoryApiKeyStore("or-key"), InMemoryApiKeyStore("fal-key"))
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val backends = ChatBackends(fake, fake, fakeImages, fakeImages)
        val mediaDir = tempDir("r6c-media")
        val images = ImageStore(MediaRepository(store), mediaDir)
        val ravens =
            Ravens(AgentDirectory(root)).apply {
                if (primary() == null) {
                    createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
                }
            }
        val timerStore = FileTimerStore(ravens.directory, clock)
        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = repository,
                store = store,
                settings = settings,
                keys = keys,
                backends = backends,
                images = images,
                io = Dispatchers.IO,
                clock = { clock.nowMillis() },
                providers = { provider },
                timerStore = timerStore,
            )
        val timers =
            RavenTimers(
                process = process,
                store = timerStore,
                host = replies.host,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ConversationRepository>(repository)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(keys)
                replace<Ravens>(ravens)
                replace<ChatBackends>(backends)
                replace<ImageStore>(images)
                replace<RavenReplies>(replies)
                replace<RavenTimers>(timers)
            }
        return GraphHarness(
            process = process,
            fakeAlarms = fakeAlarms,
            fakeWork = fakeWork,
            fakePermissions = fakePermissions,
            fakePower = fakePower,
            store = store,
            ravens = ravens,
            timerStore = timerStore,
            graph = graph,
            mediaDir = mediaDir,
        )
    }

    // --- 1. Scripted set_timer -> TimersSheet -> Cancel -> Empty state ----------------------------

    @Test
    fun scriptedTimerLandsInStoreShowsInTimersSheetAndCancelRemovesSchedule() {
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "c1",
                                    "set_timer",
                                    """{"label":"Tea break","prompt":"Stretch now","in_minutes":20,"exact":true}""",
                                ),
                                ModelToolCall(
                                    "c2",
                                    "set_timer",
                                    """{"label":"Inbox sweep","prompt":"Scan inbox","every_minutes":120,"exact":false}""",
                                ),
                            ),
                    ),
                    ModelResponse(text = "Both timers are set."),
                )
            )

        createHarness(provider).use { h ->
            // Seed a third timer that was auto-paused after 3 consecutive failures so the sheet
            // proves paused-after-failures rendering as well.
            val paused =
                h.timerStore
                    .create(
                        agentId = h.primaryId,
                        label = "Broken sync",
                        prompt = "Sync status",
                        schedule =
                            TimerSchedule.Recurring(
                                everyMinutes = 120,
                                nextAtMillis = h.fakeWork.clock.nowMillis + 120.minutes.inWholeMilliseconds,
                            ),
                        exact = false,
                        nowMillis = h.fakeWork.clock.nowMillis,
                    )
                    .timer
            repeat(3) { h.timerStore.recordRunOutcome(h.primaryId, paused.id, succeeded = false) }

            // Trigger scripted model call to create the two active timers.
            h.graph.conversation.open(h.primaryConversationId)
            assertTrue(h.graph.conversation.send("Set my timers"))
            awaitCondition {
                !h.graph.conversation.isStreaming.peek() &&
                    h.timerStore.list(h.primaryId).size == 3
            }

            val tea = h.timerStore.list(h.primaryId).single { it.label == "Tea break" }
            val sweep = h.timerStore.list(h.primaryId).single { it.label == "Inbox sweep" }
            val teaAlarm = AndroidTimerScheduler.alarmName(h.primaryId, tea.id)
            val sweepWork = AndroidTimerScheduler.workName(h.primaryId, sweep.id)

            awaitCondition {
                h.fakeAlarms.pending.any { it.alarm.name == teaAlarm } &&
                    h.fakeWork.pendingWork.any { it.name == sweepWork } &&
                    h.graph.timers.timers(h.primaryId).peek().size == 3
            }

            // Open RavenEditorScreen and verify the Timers row + TimersSheet + one-tap Cancel.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = h.process) {
                    RavenRoot(h.graph, initialRoute = ChatRoute.EditRaven(h.primaryId))
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    fun tapRect(r: Rect) =
                        app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)
                    fun scrollTo(text: String) {
                        repeat(8) {
                            val r = onScreen(text)
                            if (r != null && r.bottom / app.density <= 870f) return
                            app.drag(200f, 700f, 200f, 300f)
                            app.settle()
                        }
                        error("Couldn't scroll \"$text\" into view")
                    }

                    // Editor row shows live count including paused count.
                    scrollTo("3 timers · 1 paused")
                    assertNotNull(onScreen("Timers"))
                    assertNotNull(onScreen("3 timers · 1 paused"))

                    // Open the Timers sheet.
                    tapRect(checkNotNull(onScreen("3 timers · 1 paused")))
                    app.settle()

                    assertNotNull(onScreen("Tea break"), "One-shot timer label must show")
                    assertNotNull(onScreen("Inbox sweep"), "Recurring timer label must show")
                    assertNotNull(onScreen("around "), "A timer that may run late says so")
                    assertNotNull(onScreen("Every 2 hours"), "Repeat interval must show")
                    assertNotNull(onScreen("Broken sync"), "Paused timer must show")
                    assertNotNull(
                        onScreen("Paused: it failed 3 times in a row"),
                        "Paused-after-failures reason must show",
                    )

                    // With the other two there's no room left in the day for it: it says so.
                    tapRect(checkNotNull(onScreen("Start Broken sync again")))
                    awaitCondition {
                        app.settle()
                        onScreen("Too many timers are running to start Broken sync again") != null
                    }
                    assertEquals(TimerStatus.Paused, h.timerStore.find(h.primaryId, paused.id)?.status)

                    // One-tap Cancel on Tea break removes it from store AND cancels OS alarm.
                    tapRect(checkNotNull(onScreen("Cancel Tea break")) { "No Cancel button for Tea break" })
                    awaitCondition {
                        h.timerStore.find(h.primaryId, tea.id) == null &&
                            h.fakeAlarms.pending.none { it.alarm.name == teaAlarm } &&
                            h.graph.timers.timers(h.primaryId).peek().size == 2
                    }
                    app.settle()
                    assertNull(onScreen("Tea break"), "Cancelled timer must leave the sheet")

                    // Starting it again clears the failures and schedules it with the OS.
                    tapRect(checkNotNull(onScreen("Start Broken sync again")))
                    awaitCondition {
                        h.timerStore.find(h.primaryId, paused.id)?.status == TimerStatus.Active &&
                            h.fakeWork.pendingWork.any {
                                it.name == AndroidTimerScheduler.workName(h.primaryId, paused.id)
                            }
                    }
                    awaitCondition {
                        app.settle()
                        onScreen("Paused") == null
                    }
                    assertNull(onScreen("Too many timers"), "Said once, not forever")

                    // Cancel the other two timers -> Work cancelled & empty state shown.
                    tapRect(checkNotNull(onScreen("Cancel Inbox sweep")))
                    awaitCondition {
                        h.timerStore.find(h.primaryId, sweep.id) == null &&
                            h.fakeWork.status(sweepWork).peek() == WorkStatus.Idle
                    }
                    app.settle()
                    tapRect(checkNotNull(onScreen("Cancel Broken sync")))
                    awaitCondition {
                        h.timerStore.list(h.primaryId).isEmpty() &&
                            h.graph.timers.timers(h.primaryId).peek().isEmpty()
                    }
                    app.settle()

                    assertNotNull(onScreen("No upcoming timers"), "Empty state must render once all timers are cancelled")
                }

            assertEquals(
                0,
                subscriberCount(h.graph.timers.timers(h.primaryId)),
                "Unmounting editor & sheet must release timers signal subscribers",
            )
        }
    }

    // --- 2. Alarm wake -> TimerFired -> "Timer · <label>" pill survives reopening -----------------

    @Test
    fun timerFiredWakeRendersTimerPillAboveReplyTextAndSurvivesReopening() {
        val provider = FakeModelProvider(listOf(ModelResponse(text = "Time to stretch and drink water.")))

        createHarness(provider).use { h ->
            val dueAt = h.fakeWork.clock.nowMillis + 10.minutes.inWholeMilliseconds
            val timer =
                h.timerStore
                    .create(
                        agentId = h.primaryId,
                        label = "Stretch break",
                        prompt = "Remind Ada to stretch",
                        schedule = TimerSchedule.OneShot(dueAt),
                        exact = true,
                        nowMillis = h.fakeWork.clock.nowMillis,
                    )
                    .timer
            awaitCondition {
                h.fakeAlarms.pending.any {
                    it.alarm.name == AndroidTimerScheduler.alarmName(h.primaryId, timer.id)
                }
            }

            // Fire the alarm while the conversation screen is mounted.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = h.process) {
                    RavenRoot(h.graph)
                }
                .use { app ->
                    app.settle()
                    h.fakeAlarms.advanceBy(10.minutes)
                    awaitCondition {
                        h.graph.conversation.messages.peek().lastOrNull()?.let {
                            it.role == MessageRole.Assistant &&
                                it.status.peek() == MessageStatus.Complete
                        } == true
                    }
                    app.settle()

                    val pillBounds =
                        visibleBounds(app) { label, _ -> label != null && "Timer · Stretch break" in label }
                    val replyBounds =
                        visibleBounds(app) { label, _ ->
                            label != null && "Time to stretch and drink water." in label
                        }
                    assertNotNull(pillBounds, "\"Timer · Stretch break\" pill must render")
                    assertNotNull(replyBounds, "Reply text must render")
                    assertTrue(
                        pillBounds.top < replyBounds.top,
                        "Timer pill (${pillBounds.top}) must appear above reply text (${replyBounds.top})",
                    )
                }

            // Reopen the conversation in a fresh UI mount: codec field 16 restores the pill.
            h.graph.conversation.startNew()
            h.graph.conversation.open(h.primaryConversationId)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = h.process) {
                    RavenRoot(h.graph)
                }
                .use { app ->
                    app.settle()
                    val pillAfterReopen =
                        visibleBounds(app) { label, _ -> label != null && "Timer · Stretch break" in label }
                    assertNotNull(pillAfterReopen, "Timer pill must survive reopening the conversation")
                }
        }
    }

    // --- 3. Deleting a raven cancels its timers & OS schedules before its folder goes -------------

    @Test
    fun deletingARavenCancelsItsTimersAndOsSchedulesBeforeDeletingFolder() {
        val provider = FakeModelProvider(emptyList())

        createHarness(provider).use { h ->
            val muninn =
                h.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0)))
            val now = h.fakeWork.clock.nowMillis
            val oneShot =
                h.timerStore
                    .create(
                        agentId = muninn.id,
                        label = "Flight check",
                        prompt = "Check flight",
                        schedule = TimerSchedule.OneShot(now + 30.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            val recurring =
                h.timerStore
                    .create(
                        agentId = muninn.id,
                        label = "Daily notes",
                        prompt = "Summarize notes",
                        schedule =
                            TimerSchedule.Recurring(
                                everyMinutes = 120,
                                nextAtMillis = now + 120.minutes.inWholeMilliseconds,
                            ),
                        exact = false,
                        nowMillis = now,
                    )
                    .timer
            val alarmName = AndroidTimerScheduler.alarmName(muninn.id, oneShot.id)
            val workName = AndroidTimerScheduler.workName(muninn.id, recurring.id)

            awaitCondition {
                h.fakeAlarms.pending.any { it.alarm.name == alarmName } &&
                    h.fakeWork.pendingWork.any { it.name == workName }
            }

            val muninnHome = h.ravens.directory.home(muninn.id).root
            assertTrue(muninnHome.exists())

            deleteRaven(h.graph, muninn.id)

            awaitCondition {
                !muninnHome.exists() &&
                    h.fakeAlarms.pending.none { it.alarm.name == alarmName } &&
                    h.fakeWork.status(workName).peek() == WorkStatus.Idle
            }
            assertTrue(h.timerStore.list(muninn.id).isEmpty())
            assertFalse(muninnHome.exists(), "Deleting timers must not recreate the deleted raven folder")
        }
    }

    // --- 4. Cold start eagerly initializes RavenTimers and runs rearmAll() ------------------------

    @Test
    fun coldBackgroundCreateRavenGraphEagerlyInitializesTimersAndRearmsPersistedTimers() {
        val dataDir = tempDir("r6c-cold-start")
        val ravensDir = File(dataDir, "raven/ravens")
        val dir = AgentDirectory(ravensDir)
        val primary =
            dir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()),
                    primary = true,
                )
            )

        // Persist a future timer on disk before the cold process starts.
        val now = System.currentTimeMillis()
        val persisted =
            FileTimerStore(dir)
                .create(
                    agentId = primary.id,
                    label = "Cold-start check",
                    prompt = "Run after restart",
                    schedule = TimerSchedule.OneShot(now + 60.minutes.inWholeMilliseconds),
                    exact = true,
                    nowMillis = now,
                )
                .timer

        val process = TestProcessHost(initialForeground = false, dataDir = dataDir.absolutePath)
        val fakeAlarms = FakeAlarms(process, initialExactAllowed = true)
        process.put(AlarmsProcessKey, fakeAlarms)

        // Cold background start: no Activity, no manual access to graph.timers.
        val graph = createRavenGraph(process)
        try {
            val expectedAlarm = AndroidTimerScheduler.alarmName(primary.id, persisted.id)
            awaitCondition { fakeAlarms.pending.any { it.alarm.name == expectedAlarm } }
        } finally {
            process.close()
        }
    }

    // --- 5. Settings "Exact alarms" row shown only when exactAllowed is false ---------------------

    @Test
    fun settingsShowsExactAlarmsRowOnlyWhenExactAlarmsNeedGrantAndOpensSettings() {
        val provider = FakeModelProvider(emptyList())

        createHarness(provider, exactAllowed = true).use { h ->
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = h.process) {
                    RavenRoot(h.graph, initialRoute = ChatRoute.SettingsSection(SettingsPage.Notifications))
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    fun scrollToBottom() {
                        repeat(8) {
                            app.drag(200f, 700f, 200f, 300f)
                            app.settle()
                        }
                    }

                    // Exact alarms already allowed -> row must be hidden.
                    scrollToBottom()
                    assertNull(onScreen("Exact alarms"), "Exact alarms row must hide when already allowed")

                    // Revoke exact alarm access -> row appears reactively with fallback explanation.
                    h.fakeAlarms.setExactAllowed(false)
                    app.settle()
                    val row = onScreen("Exact alarms")
                    assertNotNull(row, "Exact alarms row must appear when OS requires grant")
                    assertNotNull(
                        onScreen("Exact timers fall back to inexact without it"),
                        "Subtitle must explain inexact fallback",
                    )

                    // Tapping opens SpecialAccess.ExactAlarms system setting.
                    app.tap(row.exactCenterX() / app.density, row.exactCenterY() / app.density)
                    app.settle()
                    assertEquals(SpecialAccess.ExactAlarms, h.fakePermissions.lastOpenedSettings)

                    // Granting exact alarms hides the row again reactively.
                    h.fakeAlarms.setExactAllowed(true)
                    app.settle()
                    assertNull(onScreen("Exact alarms"), "Row must disappear once exact alarms are granted")
                }

            assertEquals(
                0,
                subscriberCount(h.process.alarms.exactAllowed),
                "Leaving Settings must release exactAllowed subscribers",
            )
        }
    }

    // --- 6. RavenTimers releases its subscribers on close -----------------------------------------

    @Test
    fun ravenTimersReleasesThermalSubscribersWhenClosed() {
        val provider = FakeModelProvider(emptyList())
        val h = createHarness(provider)
        try {
            assertTrue(
                subscriberCount(h.process.power.thermalStatus) > 0,
                "Active RavenTimers (AndroidTimerScheduler) observes thermalStatus",
            )
            h.graph.timers.close()
            h.graph.ravenReplies.close()
            assertEquals(
                0,
                subscriberCount(h.process.power.thermalStatus),
                "Closing RavenTimers and RavenReplies must leave zero thermalStatus subscribers",
            )
        } finally {
            h.close()
        }
    }

    // --- 7. Pure JVM TimerFormatting rules --------------------------------------------------------

    @Test
    fun timerFormattingFormatsLocalZoneTimesIntervalsPrecisionAndPauseState() {
        val zone = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(2026, 12, 7, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val sameDay = ZonedDateTime.of(2026, 12, 7, 14, 30, 0, 0, zone).toInstant().toEpochMilli()
        val nextDay = ZonedDateTime.of(2026, 12, 8, 9, 5, 0, 0, zone).toInstant().toEpochMilli()
        val laterYear = ZonedDateTime.of(2026, 12, 20, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val nextYear = ZonedDateTime.of(2027, 1, 3, 7, 15, 0, 0, zone).toInstant().toEpochMilli()

        assertEquals("Today, 14:30", TimerFormatting.formatNextTime(sameDay, now, zone, Locale.UK))
        assertEquals("Tomorrow, 09:05", TimerFormatting.formatNextTime(nextDay, now, zone, Locale.UK))
        assertEquals("Dec 20, 08:00", TimerFormatting.formatNextTime(laterYear, now, zone, Locale.UK))
        assertEquals("Jan 3, 2027, 07:15", TimerFormatting.formatNextTime(nextYear, now, zone, Locale.UK))
        // A 12-hour locale gets its own clock (CLDR puts a narrow no-break space before PM).
        assertEquals(
            "Today, 2:30 PM",
            TimerFormatting.formatNextTime(sameDay, now, zone, Locale.US).replace('\u202f', ' '),
        )

        // Different local zone formats the same instant in that zone.
        val tokyo = ZoneId.of("Asia/Tokyo")
        val instant = Instant.parse("2026-12-07T00:00:00Z").toEpochMilli()
        assertEquals(
            "Today, 09:00",
            TimerFormatting.formatNextTime(instant, instant, tokyo, Locale.UK),
        )

        assertEquals("One-time", TimerFormatting.formatSchedule(TimerSchedule.OneShot(sameDay)))
        assertEquals("Every 30 min", TimerFormatting.formatSchedule(TimerSchedule.Recurring(30, sameDay)))
        assertEquals("Every hour", TimerFormatting.formatSchedule(TimerSchedule.Recurring(60, sameDay)))
        assertEquals("Every 2 hours", TimerFormatting.formatSchedule(TimerSchedule.Recurring(120, sameDay)))
        assertEquals("Every 1h 30m", TimerFormatting.formatSchedule(TimerSchedule.Recurring(90, sameDay)))
        assertEquals("Every day", TimerFormatting.formatSchedule(TimerSchedule.Recurring(1440, sameDay)))
        assertEquals("Every 2 days", TimerFormatting.formatSchedule(TimerSchedule.Recurring(2880, sameDay)))

        val activeTimer =
            AgentTimer(
                id = "tmr_1",
                agentId = "huginn",
                label = "Standup",
                prompt = "Prep standup",
                schedule = TimerSchedule.Recurring(60, sameDay),
                exact = true,
                createdAtMillis = now,
            )
        val pausedTimer =
            activeTimer.copy(
                id = "tmr_2",
                status = TimerStatus.Paused,
                consecutiveFailures = 3,
                pauseReason = "Auto-paused after 3 consecutive failed runs",
            )
        assertEquals(
            "Today, 14:30 · Every hour",
            TimerFormatting.formatDetailsLine(activeTimer, now, zone, Locale.UK),
        )
        assertEquals(
            "Today, around 14:30 · Every hour",
            TimerFormatting.formatDetailsLine(activeTimer.copy(exact = false), now, zone, Locale.UK),
        )
        assertEquals(
            "Today, 14:30",
            TimerFormatting.formatDetailsLine(
                activeTimer.copy(schedule = TimerSchedule.OneShot(sameDay)),
                now,
                zone,
                Locale.UK,
            ),
        )
        assertNull(TimerFormatting.formatPauseNotice(activeTimer))
        assertEquals("Paused: it failed 3 times in a row", TimerFormatting.formatPauseNotice(pausedTimer))
        assertEquals("None", TimerFormatting.countSummary(emptyList()))
        assertEquals("1 timer", TimerFormatting.countSummary(listOf(activeTimer)))
        assertEquals("2 timers · 1 paused", TimerFormatting.countSummary(listOf(activeTimer, pausedTimer)))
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
