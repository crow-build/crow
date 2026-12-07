package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.runtime.TestProcessHost
import crow.schema.Schemas
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.subscriberCount
import crow.system.Alarm
import crow.system.Constraints
import crow.system.FakeAlarms
import crow.system.FakeForeground
import crow.system.FakePower
import crow.system.FakeWork
import crow.system.ForegroundProcessKey
import crow.system.ForegroundType
import crow.system.Network
import crow.system.PowerProcessKey
import crow.system.ThermalStatus
import crow.system.WorkProcessKey
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.AlarmsProcessKey
import crow.system.alarms
import crow.system.foreground
import crow.system.power
import crow.system.work
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Deterministic tests verifying [AgentHost]'s single-task foreground-service lifecycle, `stoppable`
 * wiring to [AgentHost.stopAll], [crow.system.ForegroundStart.NotAllowed] expedited `Work`
 * fallback, `BOOT_COMPLETED`/ineligible-alarm refusal, and resumed prior-turn text rebuild
 * (`RAVEN-R6.md` §§2–3).
 */
class AgentHostForegroundTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun createDirectory(
        root: File = tempDir("agent-host-fgs"),
        vararg names: String = arrayOf("Huginn", "Muninn"),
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

    private fun foregroundConfig(profiles: List<AgentProfile>): AgentForegroundConfig {
        val names = profiles.associate { it.id to it.identity.name }
        return AgentForegroundConfig(
            channelId = "raven:status",
            notificationId = "raven:status",
            title = "Raven",
            type = ForegroundType.SpecialUse,
            formatText = { activeIds ->
                if (activeIds.size == 1) {
                    val name = names[activeIds.single()] ?: "Raven"
                    "$name is working…"
                } else {
                    "${activeIds.size} ravens working…"
                }
            },
        )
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

    private fun readEvents(dir: AgentDirectory, agentId: String): List<AgentEvent> {
        val file = File(dir.home(agentId).root, "events.wal")
        if (!file.isFile) return emptyList()
        return FileAgentEventLog(file, fsync = false).use { log -> log.readFrom(0L).map { it.event } }
    }

    private fun destructiveTool(name: String = "danger"): AgentTool<String> =
        object : AgentTool<String> {
            override val name: String = name
            override val description: String = "Destructive test tool"
            override val parameters =
                Schemas.objectOf<String> {
                    field("v", { it }, Schemas.string())
                    construct { m -> m["v"] as String }
                }
            override val risk: ToolRisk = ToolRisk.Destructive
            override val requiresApproval: Boolean = true

            override suspend fun execute(
                args: String,
                context: ToolCallContext,
            ): ToolExecutionResult = ToolExecutionResult("ok", provenance = Provenance.Trusted)
        }

    @Test
    fun singleSpecialUseForegroundTaskTracksMultipleAgentsAndStopsWhenIdle() {
        TestProcessHost().use { process ->
            val fakeFg = assertIs<FakeForeground>(process.foreground)
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
            val huginn = profiles[0].id
            val muninn = profiles[1].id

            val huginnEntered = CompletableDeferred<Unit>()
            val huginnRelease = CompletableDeferred<Unit>()
            val muninnEntered = CompletableDeferred<Unit>()
            val muninnRelease = CompletableDeferred<Unit>()

            val huginnProvider =
                FakeModelProvider { _, _ ->
                    huginnEntered.complete(Unit)
                    huginnRelease.await()
                    ModelResponse("huginn done")
                }
            val muninnProvider =
                FakeModelProvider { _, _ ->
                    muninnEntered.complete(Unit)
                    muninnRelease.await()
                    ModelResponse("muninn done")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { id ->
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = if (id == huginn) huginnProvider else muninnProvider,
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    assertTrue(fakeFg.activeTasks.isEmpty(), "No FGS when idle")

                    host.enqueue(
                        huginn,
                        InboxEvent.UserMessage("h1", "hi", createdAtMillis = 1L),
                        canStartForeground = true,
                    )
                    awaitCondition { huginnEntered.isCompleted }
                    awaitCondition { fakeFg.activeTasks.size == 1 }

                    val task1 = fakeFg.activeTasks.single()
                    assertEquals("raven:status", task1.id)
                    assertEquals(ForegroundType.SpecialUse, task1.type)
                    assertTrue(task1.stoppable)
                    assertEquals("Huginn is working…", task1.notification.text)

                    // Second concurrent agent shares the SAME single foreground task and updates text.
                    host.enqueue(
                        muninn,
                        InboxEvent.UserMessage("m1", "hi", createdAtMillis = 2L),
                        canStartForeground = true,
                    )
                    awaitCondition { muninnEntered.isCompleted }
                    awaitCondition {
                        fakeFg.notificationFor("raven:status")?.text == "2 ravens working…"
                    }
                    assertEquals(1, fakeFg.activeTasks.size, "Must stay a single FGS task")

                    // First finishes -> text narrows to the remaining running agent.
                    huginnRelease.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    awaitCondition {
                        fakeFg.notificationFor("raven:status")?.text == "Muninn is working…"
                    }
                    assertEquals(1, fakeFg.activeTasks.size)

                    // Last finishes -> FGS stops immediately.
                    muninnRelease.complete(Unit)
                    awaitCondition { host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
                    awaitCondition { fakeFg.activeTasks.isEmpty() }
                }
        }
    }

    @Test
    fun stopActionOnForegroundNotificationCallsStopAll() {
        TestProcessHost().use { process ->
            val fakeFg = assertIs<FakeForeground>(process.foreground)
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
            val huginn = profiles[0].id
            val muninn = profiles[1].id

            val huginnEntered = CompletableDeferred<Unit>()
            val muninnEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val provider =
                FakeModelProvider { req, _ ->
                    if ("huginn-go" in req.messages.last().content) huginnEntered.complete(Unit)
                    if ("muninn-go" in req.messages.last().content) muninnEntered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ModelResponse("late")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    host.enqueue(
                        huginn,
                        InboxEvent.UserMessage("h1", "huginn-go", createdAtMillis = 1L),
                        canStartForeground = true,
                    )
                    host.enqueue(
                        muninn,
                        InboxEvent.UserMessage("m1", "muninn-go", createdAtMillis = 2L),
                        canStartForeground = true,
                    )
                    awaitCondition { huginnEntered.isCompleted && muninnEntered.isCompleted }
                    awaitCondition { fakeFg.activeTasks.size == 1 }

                    assertTrue(fakeFg.stopByUser("raven:status"))
                    release.complete(Unit)

                    awaitCondition {
                        host.observe(huginn).peek()?.status == AgentRunStatus.Stopped &&
                            host.observe(muninn).peek()?.status == AgentRunStatus.Stopped
                    }
                    awaitCondition { fakeFg.activeTasks.isEmpty() }
                    assertTrue(readEvents(dir, huginn).last() is AgentEvent.RunStopped)
                    assertTrue(readEvents(dir, muninn).last() is AgentEvent.RunStopped)
                }
        }
    }

    @Test
    fun foregroundNotAllowedFallsBackToExpeditedWorkWithConnectedNetwork() {
        TestProcessHost(initialForeground = false).use { process ->
            val fakeFg = FakeForeground(process, initialStartAllowed = false)
            val fakeWork = FakeWork(process)
            process.put(ForegroundProcessKey, fakeFg)
            process.put(WorkProcessKey, fakeWork)

            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val id = profiles.single().id
            val provider = FakeModelProvider(listOf(ModelResponse("ran via expedited work")))

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    host.enqueue(
                        id,
                        InboxEvent.UserMessage("u1", "hello", createdAtMillis = 1L),
                        canStartForeground = true,
                    )

                    assertTrue(fakeFg.activeTasks.isEmpty(), "NotAllowed must not start FGS")
                    val workName = AgentHost.expeditedWorkName(id)
                    assertEquals(WorkStatus.Scheduled, process.work.status(workName).peek())
                    val job = assertNotNull(fakeWork.pendingWork.firstOrNull { it.name == workName })
                    assertEquals(WorkSchedule.Once(expedited = true), job.schedule)
                    assertEquals(Constraints(network = Network.Connected), job.constraints)
                    assertTrue(provider.recordedRequests.isEmpty(), "Waiting for expedited Work")

                    // Firing the expedited Work completes the agent run cleanly.
                    fakeWork.advanceBy(Duration.ZERO)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("ran via expedited work", host.observe(id).peek()?.streamingText)
                    assertTrue(fakeFg.activeTasks.isEmpty())
                }
        }
    }

    @Test
    fun expeditedWorkWaitsOutSevereHeatHoldsTheProcessForTheRunAndStopCancelsIt() {
        TestProcessHost(initialForeground = false).use { process ->
            val fakeFg = FakeForeground(process, initialStartAllowed = false)
            val fakeWork = FakeWork(process)
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.None)
            process.put(ForegroundProcessKey, fakeFg)
            process.put(WorkProcessKey, fakeWork)
            process.put(PowerProcessKey, fakePower)

            val (dir, profiles) = createDirectory()
            val (huginn, muninn) = profiles.map { it.id }
            val release = CompletableDeferred<Unit>()
            val provider =
                FakeModelProvider { _, _ ->
                    release.await()
                    ModelResponse("brief")
                }

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    val timer = InboxEvent.TimerFired("t1", "Brief", "Summarize", createdAtMillis = 1L)
                    host.enqueue(huginn, timer)
                    val workName = AgentHost.expeditedWorkName(huginn)
                    awaitCondition { process.work.status(workName).peek() == WorkStatus.Scheduled }

                    // Severe by the time the job runs: a background wake waits for a cooler retry.
                    fakePower.setThermalStatus(ThermalStatus.Severe)
                    fakeWork.advanceBy(Duration.ZERO)
                    awaitCondition { process.work.status(workName).peek() == WorkStatus.Scheduled }
                    assertTrue(provider.recordedRequests.isEmpty(), "No run while Severe")

                    // Cooler: the retry runs, and its job stays Running until the run settles.
                    fakePower.setThermalStatus(ThermalStatus.Moderate)
                    fakeWork.advanceBy(30.minutes)
                    awaitCondition { provider.recordedRequests.isNotEmpty() }
                    assertEquals(WorkStatus.Running, process.work.status(workName).peek())
                    release.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    awaitCondition { process.work.status(workName).peek() == WorkStatus.Idle }

                    // Stop before the job runs cancels it.
                    host.enqueue(muninn, timer.copy(timerId = "t2"))
                    val muninnWork = AgentHost.expeditedWorkName(muninn)
                    awaitCondition { process.work.status(muninnWork).peek() == WorkStatus.Scheduled }
                    host.stop(muninn)
                    awaitCondition { process.work.status(muninnWork).peek() == WorkStatus.Idle }
                }
        }
    }

    @Test
    fun backgroundWakeWithoutExemptionAndBootAlarmNeverStartForegroundService() {
        TestProcessHost(initialForeground = false).use { process ->
            val fakeFg = FakeForeground(process, initialStartAllowed = true)
            val fakeWork = FakeWork(process)
            val fakeAlarms = FakeAlarms(process, initialExactAllowed = false)
            process.put(ForegroundProcessKey, fakeFg)
            process.put(WorkProcessKey, fakeWork)
            process.put(AlarmsProcessKey, fakeAlarms)

            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val id = profiles.single().id
            val provider = FakeModelProvider(listOf(ModelResponse("ok 1"), ModelResponse("ok 2")))

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    // 1. Direct background wake with canStartForeground = false never touches FGS.
                    host.enqueue(
                        id,
                        InboxEvent.TimerFired("t1", "Check", "ping", createdAtMillis = 1L),
                        canStartForeground = false,
                    )
                    assertTrue(fakeFg.activeTasks.isEmpty())
                    assertNull(fakeFg.lastNotificationFor("raven:status"))
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.expeditedWorkName(id)).peek(),
                    )
                    fakeWork.advanceBy(Duration.ZERO)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertNull(fakeFg.lastNotificationFor("raven:status"))

                    // 2. Simulated BOOT_COMPLETED / inexact alarm (AlarmScope.canStartForeground == false)
                    //    must never start FGS even if a handler passed canStartForeground = true.
                    //    Withhold network briefly so the fallback expedited Work stays Scheduled to inspect.
                    fakeWork.setConstraints(network = Network.None)
                    var alarmSawCanStartFg: Boolean? = null
                    process.alarms.register("boot-check") { payload ->
                        alarmSawCanStartFg = canStartForeground
                        host.enqueue(
                            payload,
                            InboxEvent.TimerFired("t2", "Boot", "after boot", createdAtMillis = 2L),
                            canStartForeground = canStartForeground,
                        )
                    }
                    process.alarms.set(
                        Alarm(
                            name = "boot-alarm",
                            handler = "boot-check",
                            payload = id,
                            at = Instant.ofEpochMilli(fakeWork.clock.nowMillis + 5_000L),
                        )
                    )
                    fakeAlarms.advanceBy(5.seconds)
                    awaitCondition { alarmSawCanStartFg != null }
                    assertFalse(checkNotNull(alarmSawCanStartFg))
                    assertNull(fakeFg.lastNotificationFor("raven:status"))
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.expeditedWorkName(id)).peek(),
                    )
                    // Restoring network lets the expedited Work execute without starting FGS.
                    fakeWork.setConstraints(network = Network.Unmetered)
                    awaitCondition { host.observe(id).peek()?.streamingText == "ok 2" }
                    assertNull(fakeFg.lastNotificationFor("raven:status"))
                }
        }
    }

    @Test
    fun waitingForApprovalImmediatelyStopsForegroundService() {
        TestProcessHost().use { process ->
            val fakeFg = assertIs<FakeForeground>(process.foreground)
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val id = profiles.single().id
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse(
                            "",
                            toolCalls = listOf(ModelToolCall("c1", "danger", """{"v":"x"}""")),
                        )
                    )
                )

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(destructiveTool())),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    host.enqueue(
                        id,
                        InboxEvent.UserMessage("u1", "do it", createdAtMillis = 1L),
                        canStartForeground = true,
                    )
                    awaitCondition {
                        host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval
                    }
                    awaitCondition { fakeFg.activeTasks.isEmpty() }
                }
        }
    }

    @Test
    fun appComingToForegroundPromotesWaitingExpeditedRecoveryAndCancelsWork() {
        TestProcessHost(initialForeground = false).use { process ->
            val fakeFg = assertIs<FakeForeground>(process.foreground)
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val id = profiles.single().id
            val wal = File(dir.home(id).root, "events.wal")
            FileAgentEventLog(wal, fsync = false).use { log ->
                log.append(AgentEvent.RunStarted("run_1", listOf(1L), 100L))
                log.append(AgentEvent.UserMessage("m1", "go", Provenance.Trusted, 101L))
                log.append(
                    AgentEvent.AssistantMessage(
                        runId = "run_1",
                        text = "Prior durable turn.",
                        toolCalls = listOf(ModelToolCall("c1", "echo", """{"v":"1"}""")),
                        timestampMillis = 102L,
                    )
                )
                log.append(
                    AgentEvent.ToolCallRequested("run_1", "c1", "echo", """{"v":"1"}""", false, 103L)
                )
                log.append(AgentEvent.ToolCallStarted("run_1", "c1", "echo", 104L))
                log.append(
                    AgentEvent.ToolResult("run_1", "c1", "echo", "ok", false, Provenance.Trusted, 105L)
                )
            }
            val fakeWork = assertIs<FakeWork>(process.work)
            // Keep raven:recover scheduled so API 26-29 path (lastExit == null) resumes.
            fakeWork.register(AgentHost.RECOVER_WORK_HANDLER) { crow.system.WorkResult.Success }
            fakeWork.enqueue(
                crow.system.Work(
                    name = AgentHost.RECOVER_WORK_NAME,
                    handler = AgentHost.RECOVER_WORK_HANDLER,
                    schedule = WorkSchedule.Once(delay = AgentHost.RECOVER_DELAY),
                    constraints = Constraints(network = Network.Connected),
                )
            )
            fakeWork.simulateProcessRestart(forceStop = false)

            val provider = FakeModelProvider(listOf(ModelResponse("Second turn finished.")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
                .use { host ->
                    // Cold start before Activity.onStart (isForeground == false): does NOT start FGS.
                    host.recoverOpenRuns()
                    awaitCondition {
                        process.work.status(AgentHost.expeditedWorkName(id)).peek() ==
                            WorkStatus.Scheduled
                    }
                    assertTrue(fakeFg.activeTasks.isEmpty())

                    // Activity.onStart flips isForeground -> true: promotes immediately and completes!
                    process.setForeground(true)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals(
                        "Prior durable turn.\n\nSecond turn finished.",
                        host.observe(id).peek()?.streamingText,
                    )
                    assertEquals(
                        WorkStatus.Idle,
                        process.work.status(AgentHost.expeditedWorkName(id)).peek(),
                    )
                    awaitCondition { fakeFg.activeTasks.isEmpty() }
                }
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun closeDisposesForegroundSubscriberAndStopsServiceWithoutStoppingRun() {
        TestProcessHost().use { process ->
            val fakeFg = assertIs<FakeForeground>(process.foreground)
            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val id = profiles.single().id
            val entered = CompletableDeferred<Unit>()
            val provider =
                FakeModelProvider { _, _ ->
                    entered.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }

            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    foreground = foregroundConfig(profiles),
                )
            flush()
            assertEquals(1, subscriberCount(process.isForeground))
            assertEquals(1, subscriberCount(process.power.thermalStatus))

            host.enqueue(
                id,
                InboxEvent.UserMessage("u1", "running", createdAtMillis = 1L),
                canStartForeground = true,
            )
            awaitCondition { entered.isCompleted && fakeFg.activeTasks.size == 1 }

            host.close()
            flush()
            assertEquals(0, subscriberCount(process.isForeground))
            assertEquals(0, subscriberCount(process.power.thermalStatus))
            assertTrue(fakeFg.activeTasks.isEmpty())
            // Uninterrupted run remains resumable (no RunStopped written).
            assertFalse(readEvents(dir, id).any { it is AgentEvent.RunStopped })
        }
    }
}
