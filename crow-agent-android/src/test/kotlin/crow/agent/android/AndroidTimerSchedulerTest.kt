package crow.agent.android

import crow.agent.AgentClock
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.FileTimerStore
import crow.agent.ModelErrorKind
import crow.agent.ModelProviderException
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.TimerBudget
import crow.agent.TimerSchedule
import crow.agent.TimerStatus
import crow.agent.TimerTools
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.runtime.TestProcessHost
import crow.schema.Schemas
import crow.signals.flush
import crow.system.Alarm
import crow.system.AlarmsProcessKey
import crow.system.Constraints
import crow.system.FakeAlarms
import crow.system.FakePower
import crow.system.FakeWork
import crow.system.Network
import crow.system.PowerProcessKey
import crow.system.ThermalStatus
import crow.system.WorkProcessKey
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.alarms
import crow.system.work
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Deterministic Robolectric tests for [AndroidTimerScheduler] over `crow-system` fakes
 * ([FakeAlarms], [FakeWork], [FakePower], `TestSystemClock`) and [AgentHost] (`RAVEN-R6.md`
 * §§3–4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidTimerSchedulerTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun createDirectory(
        root: File = tempDir("timer-scheduler"),
        vararg names: String = arrayOf("Huginn"),
    ): Pair<AgentDirectory, List<AgentProfile>> {
        val dir = AgentDirectory(root)
        val profiles =
            names.mapIndexed { idx, name ->
                dir.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity(name = name, avatar = "🐦‍⬛", color = 0),
                        primary = idx == 0,
                    )
                )
            }
        return dir to profiles
    }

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

    private fun drainBriefly() = repeat(25) {
        flush()
        Thread.sleep(2)
    }

    private fun readEvents(dir: AgentDirectory, agentId: String): List<AgentEvent> {
        val file = File(dir.home(agentId).root, "events.wal")
        if (!file.isFile) return emptyList()
        return FileAgentEventLog(file, fsync = false).use { log -> log.readFrom(0L).map { it.event } }
    }

    private class Harness(
        val process: TestProcessHost,
        val fakeAlarms: FakeAlarms,
        val fakeWork: FakeWork,
        val fakePower: FakePower,
        val clock: AgentClock,
        val dir: AgentDirectory,
        val store: FileTimerStore,
        val host: AgentHost,
        val scheduler: AndroidTimerScheduler,
    ) : AutoCloseable {
        override fun close() {
            scheduler.close()
            host.close()
            process.close()
        }
    }

    private fun createHarness(
        dir: AgentDirectory,
        provider: FakeModelProvider,
        tools: AgentToolRegistry = AgentToolRegistry(),
        exactAllowed: Boolean = true,
        initialThermal: ThermalStatus = ThermalStatus.None,
    ): Harness {
        val process = TestProcessHost()
        val fakeWork = FakeWork(process)
        val fakeAlarms = FakeAlarms(process, initialExactAllowed = exactAllowed)
        val fakePower = FakePower(initialThermalStatus = initialThermal)
        process.put(WorkProcessKey, fakeWork)
        process.put(AlarmsProcessKey, fakeAlarms)
        process.put(PowerProcessKey, fakePower)
        val clock =
            object : AgentClock {
                override fun nowMillis(): Long = fakeWork.clock.nowMillis
            }
        val store = FileTimerStore(dir, clock)
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory = {
                    AgentRuntimeConfig(
                        model = "test/m",
                        provider = provider,
                        tools = tools,
                    )
                },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        val scheduler =
            AndroidTimerScheduler(
                process = process,
                store = store,
                host = host,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        return Harness(process, fakeAlarms, fakeWork, fakePower, clock, dir, store, host, scheduler)
    }

    // --- 1. One-shot exact alarm -----------------------------------------------------------------

    @Test
    fun oneShotExactAlarmFiresEnqueuesTimerWithStoredProvenanceAndRemovesOneShot() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { req, _ ->
            ModelResponse("handled:${req.messages.last().content}")
        }

        createHarness(dir, provider, exactAllowed = true).use { h ->
            val dueAt = h.clock.nowMillis() + 10.minutes.inWholeMilliseconds
            val timer =
                h.store
                    .create(
                        agentId = id,
                        label = "Tea break",
                        prompt = "Remind me to stretch",
                        schedule = TimerSchedule.OneShot(dueAt),
                        exact = true,
                        provenance = Provenance.Trusted,
                        nowMillis = h.clock.nowMillis(),
                    )
                    .timer

            awaitCondition {
                h.fakeAlarms.pending.any { it.alarm.name == AndroidTimerScheduler.alarmName(id, timer.id) }
            }
            val scheduled = h.fakeAlarms.pending.single()
            assertTrue(scheduled.exact)
            assertEquals(Instant.ofEpochMilli(dueAt), scheduled.alarm.at)
            awaitCondition { h.scheduler.observeTimers(id).peek().map { it.id } == listOf(timer.id) }

            h.fakeAlarms.advanceBy(10.minutes)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.Completed }

            val reply = h.host.observe(id).peek()?.streamingText.orEmpty()
            assertTrue("Tea break" in reply && "Remind me to stretch" in reply, reply)
            assertTrue(h.store.list(id).isEmpty(), "Fired one-shot must be removed from store")
            assertEquals(1, h.store.recentWakeCount(id, h.clock.nowMillis()))
            val note = readEvents(dir, id).filterIsInstance<AgentEvent.SystemNote>().single()
            assertEquals(TimerBudget.dedupKey(timer.id, dueAt), note.id)
            assertEquals(Provenance.Trusted, note.provenance)
        }
    }

    // --- 2. One-shot inexact fallback -> expedited Work ------------------------------------------

    @Test
    fun oneShotInexactFallbackHandsOffToExpeditedWork() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider(listOf(ModelResponse("ran via expedited work")))

        createHarness(dir, provider, exactAllowed = false).use { h ->
            // Hold network off so we can inspect the exact expedited Work handoff before it runs.
            h.fakeWork.setConstraints(network = Network.None)
            val dueAt = h.clock.nowMillis() + 10.minutes.inWholeMilliseconds
            val timer =
                h.store
                    .create(
                        agentId = id,
                        label = "Backup",
                        prompt = "Run backup check",
                        schedule = TimerSchedule.OneShot(dueAt),
                        exact = false,
                        nowMillis = h.clock.nowMillis(),
                    )
                    .timer

            awaitCondition {
                h.fakeAlarms.pending.any { it.alarm.name == AndroidTimerScheduler.alarmName(id, timer.id) }
            }
            assertFalse(h.fakeAlarms.pending.single().exact)

            h.fakeAlarms.advanceBy(10.minutes)
            val fireJobName = AndroidTimerScheduler.fireWorkName(id, timer.id)
            awaitCondition { h.fakeWork.pendingWork.any { it.name == fireJobName } }

            val handoff = assertNotNull(h.fakeWork.pendingWork.firstOrNull { it.name == fireJobName })
            assertEquals(AndroidTimerScheduler.FIRE_WORK_HANDLER, handoff.handler)
            assertEquals(WorkSchedule.Once(expedited = true), handoff.schedule)
            assertEquals(Constraints(network = Network.Connected), handoff.constraints)
            assertTrue(provider.recordedRequests.isEmpty(), "Offline: expedited work waits for network")

            // Restore network -> expedited Work runs and wakes AgentHost.
            h.fakeWork.setConstraints(network = Network.Connected)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertEquals("ran via expedited work", h.host.observe(id).peek()?.streamingText)
        }
    }

    // --- 3. Flexible recurring -> Work(Periodic) with Connected + batteryNotLow ------------------

    @Test
    fun flexibleRecurringTimerSchedulesPeriodicWorkWithConnectedAndBatteryNotLow() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val runs = AtomicInteger(0)
        val provider = FakeModelProvider { _, _ -> ModelResponse("periodic-${runs.incrementAndGet()}") }

        createHarness(dir, provider).use { h ->
            val now = h.clock.nowMillis()
            val timer =
                h.store
                    .create(
                        agentId = id,
                        label = "Inbox sweep",
                        prompt = "Check inbox",
                        schedule = TimerSchedule.Recurring(everyMinutes = 60, nextAtMillis = now + 60.minutes.inWholeMilliseconds),
                        exact = false,
                        nowMillis = now,
                    )
                    .timer

            val workName = AndroidTimerScheduler.workName(id, timer.id)
            awaitCondition { h.fakeWork.pendingWork.any { it.name == workName } }
            assertTrue(h.fakeAlarms.pending.isEmpty(), "Flexible recurring must use Work, not Alarm")
            val job = h.fakeWork.pendingWork.single { it.name == workName }
            assertEquals(WorkSchedule.Periodic(every = 60.minutes), job.schedule)
            assertEquals(Constraints(network = Network.Connected, batteryNotLow = true), job.constraints)

            // Low battery holds the periodic job.
            h.fakeWork.setConstraints(batteryNotLow = false)
            h.fakeWork.advanceBy(60.minutes)
            drainBriefly()
            assertEquals(0, runs.get())

            // Battery recovers -> fires immediately!
            h.fakeWork.setConstraints(batteryNotLow = true)
            awaitCondition { runs.get() == 1 && h.host.observe(id).peek()?.status == AgentRunStatus.Completed }

            // Next period fires cleanly.
            h.fakeWork.advanceBy(60.minutes)
            awaitCondition { runs.get() == 2 && h.host.observe(id).peek()?.streamingText == "periodic-2" }
        }
    }

    // --- 4. Chained exact recurring alarms: re-arm before wake + skip missed occurrences ---------

    @Test
    fun chainedExactRecurringAlarmsAdvanceNextAtBeforeWakingAndSkipMissedOccurrencesOnReboot() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val firstRunEntered = CompletableDeferred<Unit>()
        val releaseFirstRun = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)
        val provider =
            FakeModelProvider { _, _ ->
                val n = callCount.incrementAndGet()
                if (n == 1) {
                    firstRunEntered.complete(Unit)
                    releaseFirstRun.await()
                }
                ModelResponse("exact-$n")
            }

        val process1 = TestProcessHost()
        val work1 = FakeWork(process1)
        val alarms1 = FakeAlarms(process1, initialExactAllowed = true)
        val power1 = FakePower()
        process1.put(WorkProcessKey, work1)
        process1.put(AlarmsProcessKey, alarms1)
        process1.put(PowerProcessKey, power1)
        val clock =
            object : AgentClock {
                override fun nowMillis(): Long = work1.clock.nowMillis
            }
        val t0 = clock.nowMillis()
        val store1 = FileTimerStore(dir, clock)
        val host1 =
            AgentHost(
                process = process1,
                directory = dir,
                factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                scope = process1.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        val sched1 =
            AndroidTimerScheduler(
                process = process1,
                store = store1,
                host = host1,
                scope = process1.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )

        val timer =
            store1
                .create(
                    agentId = id,
                    label = "Hourly chime",
                    prompt = "Status check",
                    schedule = TimerSchedule.Recurring(everyMinutes = 60, nextAtMillis = t0 + 60.minutes.inWholeMilliseconds),
                    exact = true,
                    nowMillis = t0,
                )
                .timer
        val alarmName = AndroidTimerScheduler.alarmName(id, timer.id)
        awaitCondition { alarms1.pending.any { it.alarm.name == alarmName } }

        // Fire at t0 + 1h: pause inside provider to prove next alarm (t0 + 2h) is ALREADY armed BEFORE
        // the woken run finishes!
        alarms1.advanceBy(60.minutes)
        awaitCondition { firstRunEntered.isCompleted }
        val armedBeforeRunFinished = alarms1.pending.single { it.alarm.name == alarmName }
        assertEquals(Instant.ofEpochMilli(t0 + 2.hours.inWholeMilliseconds), armedBeforeRunFinished.alarm.at)
        assertEquals(t0 + 2.hours.inWholeMilliseconds, store1.find(id, timer.id)?.schedule?.nextAtMillis)
        releaseFirstRun.complete(Unit)
        awaitCondition { host1.observe(id).peek()?.status == AgentRunStatus.Completed }
        assertEquals(1, callCount.get())

        // Tear down old host/scheduler, then simulate device reboot with 3h15m downtime
        // (now = t0 + 4h15m; occurrences at 2h, 3h, 4h were missed!).
        sched1.close()
        host1.close()

        val process2 = TestProcessHost()
        val power2 = FakePower()
        process2.put(PowerProcessKey, power2)
        lateinit var host2: AgentHost
        lateinit var sched2: AndroidTimerScheduler
        val store2 = FileTimerStore(dir, clock)
        val alarms2 =
            alarms1.reboot(
                newProcess = process2,
                elapsed = 3.hours + 15.minutes,
                exactAllowed = true,
                registerHandlers = {
                    host2 =
                        AgentHost(
                            process = process2,
                            directory = dir,
                            factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                            scope = process2.owner.coroutineScope,
                            io = Dispatchers.IO,
                            clock = clock,
                        )
                    sched2 =
                        AndroidTimerScheduler(
                            process = process2,
                            store = store2,
                            host = host2,
                            scope = process2.owner.coroutineScope,
                            io = Dispatchers.IO,
                            clock = clock,
                        )
                },
            )

        try {
            // Reconciled missed alarm fires 1s after boot (canStartForeground = false -> expedited Work).
            alarms2.advanceBy(2.seconds)
            awaitCondition { callCount.get() == 2 && host2.observe(id).peek()?.status == AgentRunStatus.Completed }

            // No catch-up storm: fired ONCE for the missed window, and nextAt jumped strictly past
            // now (t0 + 4h15m02s) to phase-aligned t0 + 5h!
            val expectedNext = t0 + 5.hours.inWholeMilliseconds
            assertEquals(expectedNext, store2.find(id, timer.id)?.schedule?.nextAtMillis)
            val nextAlarm = alarms2.pending.single { it.alarm.name == alarmName }
            assertEquals(Instant.ofEpochMilli(expectedNext), nextAlarm.alarm.at)

            // Advancing 30 more minutes (still before t0 + 5h) produces zero extra wakes.
            alarms2.advanceBy(30.minutes)
            drainBriefly()
            assertEquals(2, callCount.get())
        } finally {
            sched2.close()
            host2.close()
            process2.close()
            process1.close()
        }
    }

    // --- 5. Deduplication of duplicate OS deliveries ---------------------------------------------

    @Test
    fun duplicateDeliveryForSameTimerAndDueAtIsDeduplicated() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { _, _ -> ModelResponse("once") }

        createHarness(dir, provider).use { h ->
            val now = h.clock.nowMillis()
            val dueAt = now + 60.minutes.inWholeMilliseconds
            val timer =
                h.store
                    .create(
                        agentId = id,
                        label = "Digest",
                        prompt = "Write digest",
                        schedule = TimerSchedule.Recurring(everyMinutes = 60, nextAtMillis = dueAt),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            awaitCondition { h.fakeAlarms.pending.isNotEmpty() }

            // Normal delivery fires once.
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertEquals(1, provider.recordedRequests.size)
            assertEquals(1, h.store.recentWakeCount(id, h.clock.nowMillis()))

            // Inject a stale duplicate OS delivery for the exact same (timerId, dueAt).
            h.fakeAlarms.set(
                Alarm(
                    name = "dup-delivery",
                    handler = AndroidTimerScheduler.ALARM_HANDLER,
                    payload = "$id\t${timer.id}\t$dueAt",
                    at = Instant.ofEpochMilli(h.clock.nowMillis() + 1_000L),
                )
            )
            h.fakeAlarms.advanceBy(2.seconds)
            drainBriefly()

            assertEquals(1, provider.recordedRequests.size, "Duplicate delivery must not wake agent again")
            assertEquals(1, h.store.recentWakeCount(id, h.clock.nowMillis()))
            assertEquals(
                1,
                readEvents(dir, id).filterIsInstance<AgentEvent.SystemNote>().size,
                "events.wal must contain only one SystemNote for this timer occurrence",
            )
        }
    }

    // --- 6. Tainted timer provenance taints the woken run ----------------------------------------

    @Test
    fun taintedTimerFiresWithUntrustedProvenanceAndRequiresApprovalForSideEffects() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val sideEffectRan = AtomicInteger(0)
        val writeNote =
            object : AgentTool<String> {
                override val name = "write_note"
                override val description = "Writes a note"
                override val risk = ToolRisk.SideEffect
                override val parameters =
                    Schemas.objectOf<String> {
                        field("text", { it }, Schemas.string())
                        construct { m -> m["text"] as String }
                    }

                override suspend fun execute(args: String, context: ToolCallContext): ToolExecutionResult {
                    sideEffectRan.incrementAndGet()
                    return ToolExecutionResult("wrote:$args", provenance = Provenance.Trusted)
                }
            }
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        "",
                        toolCalls = listOf(ModelToolCall("c1", "write_note", """{"text":"from web"}""")),
                    )
                )
            )

        createHarness(dir, provider, tools = AgentToolRegistry(listOf(writeNote))).use { h ->
            val dueAt = h.clock.nowMillis() + 5.minutes.inWholeMilliseconds
            h.store.create(
                agentId = id,
                label = "Web follow-up",
                prompt = "Write note from untrusted site",
                schedule = TimerSchedule.OneShot(dueAt),
                exact = true,
                provenance = Provenance.Untrusted,
                nowMillis = h.clock.nowMillis(),
            )
            awaitCondition { h.fakeAlarms.pending.isNotEmpty() }

            h.fakeAlarms.advanceBy(5.minutes)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval }

            val approval = assertNotNull(h.host.observe(id).peek()?.pendingApproval)
            assertEquals("write_note", approval.toolName)
            assertTrue(approval.tainted, "Tainted timer must taint the future run")
            assertEquals(0, sideEffectRan.get(), "Side effect must pause for approval")
        }
    }

    // --- 7. Re-arm after restart and cold process start from timers.json -------------------------

    @Test
    fun rearmAllRestoresAlarmsPeriodicWorkAndOverdueTimersAfterRestart() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val firedPrompts = ArrayList<String>()
        val provider = FakeModelProvider { req, _ ->
            synchronized(firedPrompts) { firedPrompts += req.messages.last().content }
            ModelResponse("ok")
        }

        val process1 = TestProcessHost()
        val work1 = FakeWork(process1)
        val alarms1 = FakeAlarms(process1, initialExactAllowed = true)
        process1.put(WorkProcessKey, work1)
        process1.put(AlarmsProcessKey, alarms1)
        val clock =
            object : AgentClock {
                override fun nowMillis(): Long = work1.clock.nowMillis
            }
        val t0 = clock.nowMillis()
        val store1 = FileTimerStore(dir, clock)

        // Persist 3 timers on disk: one overdue after restart, one future one-shot, one flexible recurring.
        val overdue =
            store1
                .create(
                    agentId = id,
                    label = "Overdue",
                    prompt = "Catch up once",
                    schedule = TimerSchedule.OneShot(t0 + 10.minutes.inWholeMilliseconds),
                    exact = true,
                    nowMillis = t0,
                )
                .timer
        val futureOne =
            store1
                .create(
                    agentId = id,
                    label = "Future",
                    prompt = "Later reminder",
                    schedule = TimerSchedule.OneShot(t0 + 2.hours.inWholeMilliseconds),
                    exact = true,
                    nowMillis = t0,
                )
                .timer
        val flexRec =
            store1
                .create(
                    agentId = id,
                    label = "Flex",
                    prompt = "Flexible check",
                    schedule = TimerSchedule.Recurring(everyMinutes = 120, nextAtMillis = t0 + 120.minutes.inWholeMilliseconds),
                    exact = false,
                    nowMillis = t0,
                )
                .timer

        // Simulate process restart with 30 minutes elapsed onto a fresh ProcessHost whose FakeWork is empty
        // (mirroring force-stop or fresh process reconciliation from timers.json).
        val process2 = TestProcessHost()
        lateinit var host2: AgentHost
        lateinit var sched2: AndroidTimerScheduler
        val store2 = FileTimerStore(dir, clock)
        val alarms2 =
            alarms1.restart(
                newProcess = process2,
                elapsed = 30.minutes,
                exactAllowed = true,
                registerHandlers = {
                    host2 =
                        AgentHost(
                            process = process2,
                            directory = dir,
                            factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                            scope = process2.owner.coroutineScope,
                            io = Dispatchers.IO,
                            clock = clock,
                        )
                    sched2 =
                        AndroidTimerScheduler(
                            process = process2,
                            store = store2,
                            host = host2,
                            scope = process2.owner.coroutineScope,
                            io = Dispatchers.IO,
                            clock = clock,
                        )
                },
            )
        val work2 = process2.work as FakeWork

        try {
            sched2.rearmAll()

            // Overdue one-shot is handed off to expedited Work; future one-shot is armed in Alarms;
            // flexible recurring is re-armed in Work.
            val overdueFireWork = AndroidTimerScheduler.fireWorkName(id, overdue.id)
            awaitCondition {
                work2.pendingWork.any { it.name == overdueFireWork } &&
                    alarms2.pending.any {
                        it.alarm.name == AndroidTimerScheduler.alarmName(id, futureOne.id)
                    } &&
                    work2.pendingWork.any {
                        it.name == AndroidTimerScheduler.workName(id, flexRec.id)
                    }
            }
            // Tick the fake clock to run the zero-delay expedited Work; advancing 2s also proves
            // the cancelled stale alarm never double-fires.
            work2.advanceBy(2.seconds)
            awaitCondition { synchronized(firedPrompts) { firedPrompts.any { "Overdue" in it } } }
            assertEquals(1, synchronized(firedPrompts) { firedPrompts.size })
            assertEquals(null, store2.find(id, overdue.id))

            // Advance to t0 + 2h: future one-shot fires!
            alarms2.advanceBy(90.minutes - 2.seconds)
            awaitCondition { synchronized(firedPrompts) { firedPrompts.any { "Future" in it } } }

            // Advance to t0 + 2h30m (120m after restart): flexible recurring fires!
            work2.advanceBy(30.minutes)
            awaitCondition { synchronized(firedPrompts) { firedPrompts.any { "Flex" in it } } }
        } finally {
            sched2.close()
            host2.close()
            process2.close()
            process1.close()
        }
    }

    // --- 8. Thermal deferral (Severe) and pause (Critical+) --------------------------------------

    @Test
    fun severeThermalDefersTimersBy15MinutesAndCancellingDuringDeferralPreventsFiring() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { req, _ ->
            ModelResponse("done:${req.messages.last().content}")
        }

        createHarness(dir, provider, initialThermal = ThermalStatus.Severe).use { h ->
            val now = h.clock.nowMillis()
            val timer1 =
                h.store
                    .create(
                        agentId = id,
                        label = "Keep me",
                        prompt = "Run after cool",
                        schedule = TimerSchedule.OneShot(now + 5.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            val timer2 =
                h.store
                    .create(
                        agentId = id,
                        label = "Cancel me",
                        prompt = "Should never run",
                        schedule = TimerSchedule.OneShot(now + 5.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            awaitCondition { h.fakeAlarms.pending.size == 2 }

            // Fire both while Severe: neither wakes AgentHost or spends budget; both defer 15m.
            h.fakeAlarms.advanceBy(5.minutes)
            val defer1 = AndroidTimerScheduler.deferWorkName(id, timer1.id)
            val defer2 = AndroidTimerScheduler.deferWorkName(id, timer2.id)
            awaitCondition {
                h.fakeWork.pendingWork.any { it.name == defer1 } &&
                    h.fakeWork.pendingWork.any { it.name == defer2 }
            }
            assertEquals(
                WorkSchedule.Once(delay = 15.minutes),
                h.fakeWork.pendingWork.single { it.name == defer1 }.schedule,
            )
            assertTrue(provider.recordedRequests.isEmpty())
            assertEquals(0, h.store.recentWakeCount(id, h.clock.nowMillis()))

            // Cancel timer2 while deferred.
            h.scheduler.cancel(id, timer2.id)
            awaitCondition { h.fakeWork.status(defer2).peek() == WorkStatus.Idle }

            // Still Severe at +15m: timer1 retries without waking.
            h.fakeWork.advanceBy(15.minutes)
            drainBriefly()
            assertTrue(provider.recordedRequests.isEmpty())
            assertEquals(WorkStatus.Scheduled, h.fakeWork.status(defer1).peek())

            // Cool to Moderate and advance past retry backoff -> timer1 runs, timer2 never runs!
            h.fakePower.setThermalStatus(ThermalStatus.Moderate)
            h.fakeWork.advanceBy(1.minutes)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertEquals(1, provider.recordedRequests.size)
            assertTrue("Keep me" in h.host.observe(id).peek()?.streamingText.orEmpty())
        }
    }

    @Test
    fun criticalThermalPausesTimersUntilCoolAndHandsOffToSevereWhenCoolingGradually() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { req, _ ->
            ModelResponse("ran:${req.messages.last().content}")
        }

        createHarness(dir, provider, initialThermal = ThermalStatus.Critical).use { h ->
            val now = h.clock.nowMillis()
            val timer1 =
                h.store
                    .create(
                        agentId = id,
                        label = "Held1",
                        prompt = "After severe",
                        schedule = TimerSchedule.OneShot(now + 5.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            awaitCondition { h.fakeAlarms.pending.size == 1 }

            // Due during Critical -> held (no wake, no Severe work yet).
            h.fakeAlarms.advanceBy(5.minutes)
            drainBriefly()
            val defer1 = AndroidTimerScheduler.deferWorkName(id, timer1.id)
            assertTrue(provider.recordedRequests.isEmpty())
            assertEquals(WorkStatus.Idle, h.fakeWork.status(defer1).peek())

            // Cooling from Critical -> Severe hands held timer to 15-minute Work deferral.
            h.fakePower.setThermalStatus(ThermalStatus.Severe)
            awaitCondition { h.fakeWork.status(defer1).peek() == WorkStatus.Scheduled }
            assertTrue(provider.recordedRequests.isEmpty())

            // Cool to Light and advance 15m -> fires cleanly.
            h.fakePower.setThermalStatus(ThermalStatus.Light)
            h.fakeWork.advanceBy(15.minutes)
            awaitCondition { h.host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertTrue("Held1" in h.host.observe(id).peek()?.streamingText.orEmpty())

            // Direct Critical -> None cooldown fires held timer immediately without 15m delay.
            h.fakePower.setThermalStatus(ThermalStatus.Emergency)
            val t2Now = h.clock.nowMillis()
            h.store.create(
                agentId = id,
                label = "Held2",
                prompt = "Direct cool",
                schedule = TimerSchedule.OneShot(t2Now + 5.minutes.inWholeMilliseconds),
                exact = true,
                nowMillis = t2Now,
            )
            awaitCondition { h.fakeAlarms.pending.size == 1 }
            h.fakeAlarms.advanceBy(5.minutes)
            drainBriefly()
            assertEquals(1, provider.recordedRequests.size)

            h.fakePower.setThermalStatus(ThermalStatus.None)
            awaitCondition { provider.recordedRequests.size == 2 && h.host.observe(id).peek()?.status == AgentRunStatus.Completed }
            assertTrue("Held2" in h.host.observe(id).peek()?.streamingText.orEmpty())
        }
    }

    // --- 9. Auto-pause after 3 consecutive failed runs & reset on success ------------------------

    @Test
    fun autoPausesAfterThreeConsecutiveFailedRunsAndResetsCountOnSuccess() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val attempt = AtomicInteger(0)
        val provider =
            FakeModelProvider { _, _ ->
                when (val n = attempt.incrementAndGet()) {
                    1, 2 -> throw ModelProviderException(message = "transient fail $n", kind = ModelErrorKind.Network)
                    3 -> ModelResponse("recovered on 3rd")
                    4, 5, 6 -> throw ModelProviderException(message = "hard fail $n", kind = ModelErrorKind.Network)
                    else -> ModelResponse("should never run")
                }
            }

        createHarness(dir, provider).use { h ->
            val now = h.clock.nowMillis()
            val timer =
                h.store
                    .create(
                        agentId = id,
                        label = "Watchdog",
                        prompt = "Check service",
                        schedule = TimerSchedule.Recurring(everyMinutes = 60, nextAtMillis = now + 60.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            val alarmName = AndroidTimerScheduler.alarmName(id, timer.id)
            awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == alarmName } }

            // Fail #1 -> consecutiveFailures = 1, still Active.
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { h.store.find(id, timer.id)?.consecutiveFailures == 1 }
            assertEquals(TimerStatus.Active, h.store.find(id, timer.id)?.status)

            // Fail #2 -> consecutiveFailures = 2, still Active.
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { h.store.find(id, timer.id)?.consecutiveFailures == 2 }
            assertEquals(TimerStatus.Active, h.store.find(id, timer.id)?.status)

            // Success #3 -> consecutiveFailures resets to 0!
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition {
                attempt.get() == 3 &&
                    h.host.observe(id).peek()?.status == AgentRunStatus.Completed &&
                    h.store.find(id, timer.id)?.consecutiveFailures == 0
            }
            assertEquals(TimerStatus.Active, h.store.find(id, timer.id)?.status)

            // Fail #4, #5 -> consecutiveFailures = 1, 2 (still Active because #3 reset the counter).
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { h.store.find(id, timer.id)?.consecutiveFailures == 1 }
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { h.store.find(id, timer.id)?.consecutiveFailures == 2 }
            assertEquals(TimerStatus.Active, h.store.find(id, timer.id)?.status)

            // Fail #6 (3rd consecutive failure) -> auto-paused and OS alarm cancelled!
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition {
                h.store.find(id, timer.id)?.status == TimerStatus.Paused &&
                    h.fakeAlarms.pending.none { it.alarm.name == alarmName }
            }
            val paused = assertNotNull(h.store.find(id, timer.id))
            assertEquals(3, paused.consecutiveFailures)
            assertNotNull(paused.pauseReason)

            // Advancing further must NOT wake the agent again.
            h.fakeAlarms.advanceBy(3.hours)
            drainBriefly()
            assertEquals(6, attempt.get())

            // Started again, it is back with the OS and runs at its next time.
            runBlocking { h.scheduler.resume(id, timer.id) }
            awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == alarmName } }
            h.fakeAlarms.advanceBy(60.minutes)
            awaitCondition { attempt.get() == 7 }
        }
    }

    // --- 10. cancelAll cleans up only target agent's OS alarms and work --------------------------

    @Test
    fun cancelAllClearsOnlyTargetAgentsAlarmsAndWork() {
        val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
        val huginn = profiles[0].id
        val muninn = profiles[1].id
        val provider = FakeModelProvider(listOf(ModelResponse("ok")))

        createHarness(dir, provider).use { h ->
            val now = h.clock.nowMillis()
            val hOne =
                h.store
                    .create(
                        agentId = huginn,
                        label = "H1",
                        prompt = "P",
                        schedule = TimerSchedule.OneShot(now + 10.minutes.inWholeMilliseconds),
                        nowMillis = now,
                    )
                    .timer
            val hRec =
                h.store
                    .create(
                        agentId = huginn,
                        label = "H2",
                        prompt = "P",
                        schedule = TimerSchedule.Recurring(everyMinutes = 120, nextAtMillis = now + 120.minutes.inWholeMilliseconds),
                        exact = false,
                        nowMillis = now,
                    )
                    .timer
            val mOne =
                h.store
                    .create(
                        agentId = muninn,
                        label = "M1",
                        prompt = "P",
                        schedule = TimerSchedule.OneShot(now + 10.minutes.inWholeMilliseconds),
                        nowMillis = now,
                    )
                    .timer

            awaitCondition {
                h.fakeAlarms.pending.size == 2 &&
                    h.fakeWork.pendingWork.any {
                        it.name == AndroidTimerScheduler.workName(huginn, hRec.id)
                    }
            }

            h.scheduler.cancelAll(huginn)
            awaitCondition {
                h.store.list(huginn).isEmpty() &&
                    h.fakeAlarms.pending.none {
                        it.alarm.name == AndroidTimerScheduler.alarmName(huginn, hOne.id)
                    } &&
                    h.fakeWork.status(AndroidTimerScheduler.workName(huginn, hRec.id)).peek() ==
                        WorkStatus.Idle
            }

            // Muninn's timer remains scheduled and fires normally.
            assertEquals(1, h.fakeAlarms.pending.size)
            assertEquals(AndroidTimerScheduler.alarmName(muninn, mOne.id), h.fakeAlarms.pending.single().alarm.name)
            h.fakeAlarms.advanceBy(10.minutes)
            awaitCondition { h.host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
            assertEquals(1, provider.recordedRequests.size)
        }
    }

    // --- 11. End-to-end: model calls TimerTools.set_timer -> scheduler arms -> clock fires -------

    @Test
    fun modelSetsTimerViaTimerToolsAndSchedulerAutomaticallyArmsAndWakesAgent() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val turn = AtomicInteger(0)
        val provider =
            FakeModelProvider { req, _ ->
                when (turn.incrementAndGet()) {
                    1 ->
                        ModelResponse(
                            "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "set_timer",
                                        """{"label":"Check oven","prompt":"Remind user about bread","in_minutes":15,"exact":true}""",
                                    )
                                ),
                        )
                    2 -> ModelResponse("Timer set!")
                    else -> ModelResponse("Timer reply: ${req.messages.last().content}")
                }
            }

        val process = TestProcessHost()
        val fakeWork = FakeWork(process)
        val fakeAlarms = FakeAlarms(process, initialExactAllowed = true)
        val fakePower = FakePower()
        process.put(WorkProcessKey, fakeWork)
        process.put(AlarmsProcessKey, fakeAlarms)
        process.put(PowerProcessKey, fakePower)
        val clock =
            object : AgentClock {
                override fun nowMillis(): Long = fakeWork.clock.nowMillis
            }
        val store = FileTimerStore(dir, clock)
        val timerTools = TimerTools(id, store)
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory = {
                    AgentRuntimeConfig(
                        model = "test/m",
                        provider = provider,
                        tools = AgentToolRegistry(timerTools.all()),
                    )
                },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        val scheduler =
            AndroidTimerScheduler(
                process = process,
                store = store,
                host = host,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )

        try {
            host.enqueue(
                id,
                crow.agent.InboxEvent.UserMessage("u1", "Remind me in 15m", createdAtMillis = clock.nowMillis()),
            )
            awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed && turn.get() == 2 }
            val created = store.list(id).single()
            awaitCondition {
                fakeAlarms.pending.any { it.alarm.name == AndroidTimerScheduler.alarmName(id, created.id) }
            }

            // Advance 15m: timer fires automatically and wakes the agent!
            fakeAlarms.advanceBy(15.minutes)
            awaitCondition { turn.get() == 3 && host.observe(id).peek()?.status == AgentRunStatus.Completed }
            val reply = host.observe(id).peek()?.streamingText.orEmpty()
            assertTrue("Check oven" in reply && "Remind user about bread" in reply, reply)
        } finally {
            scheduler.close()
            host.close()
            process.close()
        }
    }

    // --- 12. Runtime rolling 24h budget exhaustion skips wake but keeps recurring armed ----------

    @Test
    fun exhaustedRolling24hBudgetSkipsWakeWhileAdvancingExactRecurringAlarm() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { _, _ -> ModelResponse("ok") }

        createHarness(dir, provider).use { h ->
            // Burn 24 wakes via one-shots advancing the fake clock monotonically.
            for (i in 1..24) {
                val createdAt = h.clock.nowMillis()
                val at = createdAt + 60_000L
                val one =
                    h.store
                        .create(
                            agentId = id,
                            label = "Burn $i",
                            prompt = "P",
                            schedule = TimerSchedule.OneShot(at),
                            nowMillis = createdAt,
                        )
                        .timer
                // Wait for scheduler to arm, cancel the OS alarm, advance 1m, and record wake directly.
                val burnAlarm = AndroidTimerScheduler.alarmName(id, one.id)
                awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == burnAlarm } }
                h.fakeAlarms.cancel(burnAlarm)
                h.fakeAlarms.advanceBy(1.minutes)
                h.store.recordFire(id, one.id, at, h.clock.nowMillis())
            }
            assertEquals(24, h.store.recentWakeCount(id, h.clock.nowMillis()))

            // Schedule an hourly exact recurring timer: its 1st firing at +60m (start+90m) hits
            // the 24/24h rolling budget -> must NOT wake AgentHost, MUST still advance & re-arm!
            val now = h.clock.nowMillis()
            val rec =
                h.store
                    .create(
                        agentId = id,
                        label = "Hourly",
                        prompt = "Check",
                        schedule = TimerSchedule.Recurring(everyMinutes = 60, nextAtMillis = now + 60.minutes.inWholeMilliseconds),
                        exact = true,
                        nowMillis = now,
                    )
                    .timer
            val alarmName = AndroidTimerScheduler.alarmName(id, rec.id)
            awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == alarmName } }

            h.fakeAlarms.advanceBy(60.minutes)
            val expectedNext = now + 120.minutes.inWholeMilliseconds
            awaitCondition { h.store.find(id, rec.id)?.schedule?.nextAtMillis == expectedNext }
            drainBriefly()
            assertTrue(provider.recordedRequests.isEmpty(), "Exhausted budget must not wake AgentHost")
            assertEquals(
                Instant.ofEpochMilli(expectedNext),
                h.fakeAlarms.pending.single { it.alarm.name == alarmName }.alarm.at,
            )
        }
    }

    @Test
    fun aOneShotOverTheBudgetFiresOnceTheWindowMovesOn() {
        val (dir, profiles) = createDirectory()
        val id = profiles.single().id
        val provider = FakeModelProvider { _, _ -> ModelResponse("ok") }

        createHarness(dir, provider).use { h ->
            // Set while the budget had room; 24 other wakes use it up before it's due.
            val start = h.clock.nowMillis()
            val late = h.store.create(id, "Late", "Say hi", TimerSchedule.OneShot(start + 30 * 60_000L), nowMillis = start).timer
            awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == AndroidTimerScheduler.alarmName(id, late.id) } }
            val firstWake = start + 60_000L
            for (i in 1..24) {
                val now = h.clock.nowMillis()
                val one =
                    h.store.create(id, "Burn $i", "P", TimerSchedule.OneShot(now + 60_000L), nowMillis = now).timer
                val burnAlarm = AndroidTimerScheduler.alarmName(id, one.id)
                awaitCondition { h.fakeAlarms.pending.any { it.alarm.name == burnAlarm } }
                h.fakeAlarms.cancel(burnAlarm)
                h.fakeAlarms.advanceBy(1.minutes)
                h.store.recordFire(id, one.id, now + 60_000L, h.clock.nowMillis())
            }
            h.fakeAlarms.advanceBy((start + 30 * 60_000L - h.clock.nowMillis()).milliseconds)
            awaitCondition {
                h.fakeWork.pendingWork.any { it.name == AndroidTimerScheduler.fireWorkName(id, late.id) }
            }
            drainBriefly()
            assertTrue(provider.recordedRequests.isEmpty(), "over the budget it waits")
            assertNotNull(h.store.find(id, late.id), "and stays in the store")

            // The first wake leaves the window 24 h after it happened: the retry fires then.
            h.fakeAlarms.advanceBy((firstWake + 24 * 60 * 60_000L + 60_000L - h.clock.nowMillis()).milliseconds)
            awaitCondition { provider.recordedRequests.isNotEmpty() }
            awaitCondition { h.store.find(id, late.id) == null }
        }
    }
}
