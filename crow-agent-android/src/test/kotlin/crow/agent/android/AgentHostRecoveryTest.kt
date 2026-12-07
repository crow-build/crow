package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentReplay
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.TestAgentClock
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.runtime.TestProcessHost
import crow.schema.Schemas
import crow.signals.flush
import crow.system.Constraints
import crow.system.FakePower
import crow.system.FakeProcessExit
import crow.system.FakeWork
import crow.system.LastExitProcessKey
import crow.system.Network
import crow.system.PowerProcessKey
import crow.system.ProcessExit
import crow.system.ProcessExitReason
import crow.system.ThermalStatus
import crow.system.Work
import crow.system.WorkProcessKey
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.work
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric recovery, watchdog (`raven:recover`), and thermal-gating tests for [AgentHost] over
 * `crow-system` fakes and [TestProcessHost] (`RAVEN-R6.md` §§2–3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentHostRecoveryTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun createDirectory(
        root: File = tempDir("agent-host-recovery"),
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

    private fun timer(id: String, payload: String, createdAtMillis: Long) =
        InboxEvent.TimerFired(
            timerId = id,
            label = "Digest",
            payload = payload,
            createdAtMillis = createdAtMillis,
        )

    private fun readEvents(dir: AgentDirectory, agentId: String): List<AgentEvent> {
        val file = File(dir.home(agentId).root, "events.wal")
        if (!file.isFile) return emptyList()
        return FileAgentEventLog(file, fsync = false).use { log -> log.readFrom(0L).map { it.event } }
    }

    private fun seedOpenRunningRun(
        dir: AgentDirectory,
        agentId: String,
        runId: String = "run_1",
        eventTimestampMillis: Long = 10_000L,
        withCompletedStep1: Boolean = false,
    ) {
        val wal = File(dir.home(agentId).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted(runId, listOf(1L), eventTimestampMillis - 20L))
            log.append(
                AgentEvent.UserMessage(
                    id = "m1",
                    text = "Do the work",
                    provenance = Provenance.Trusted,
                    timestampMillis = eventTimestampMillis - 10L,
                )
            )
            if (withCompletedStep1) {
                log.append(
                    AgentEvent.AssistantMessage(
                        runId = runId,
                        text = "",
                        toolCalls = listOf(ModelToolCall("c1", "step_one", """{"v":"a"}""")),
                        timestampMillis = eventTimestampMillis - 5L,
                    )
                )
                log.append(
                    AgentEvent.ToolCallRequested(
                        runId = runId,
                        callId = "c1",
                        toolName = "step_one",
                        argumentsJson = """{"v":"a"}""",
                        tainted = false,
                        timestampMillis = eventTimestampMillis - 4L,
                    )
                )
                log.append(
                    AgentEvent.ToolCallStarted(
                        runId = runId,
                        callId = "c1",
                        toolName = "step_one",
                        timestampMillis = eventTimestampMillis - 3L,
                    )
                )
                log.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = "c1",
                        toolName = "step_one",
                        output = "step1-ok",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = eventTimestampMillis,
                    )
                )
            }
        }
    }

    private fun seedWaitingForApprovalRun(
        dir: AgentDirectory,
        agentId: String,
        runId: String = "run_1",
        approvalId: String = "apr_run_1_t3_c1",
        eventTimestampMillis: Long = 10_000L,
    ) {
        val wal = File(dir.home(agentId).root, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            log.append(AgentEvent.RunStarted(runId, listOf(1L), eventTimestampMillis - 30L))
            log.append(
                AgentEvent.UserMessage(
                    id = "m1",
                    text = "Delete old note",
                    provenance = Provenance.Trusted,
                    timestampMillis = eventTimestampMillis - 20L,
                )
            )
            log.append(
                AgentEvent.AssistantMessage(
                    runId = runId,
                    text = "",
                    toolCalls = listOf(ModelToolCall("c1", "danger", """{"v":"note"}""")),
                    timestampMillis = eventTimestampMillis - 10L,
                )
            )
            log.append(
                AgentEvent.ToolCallRequested(
                    runId = runId,
                    callId = "c1",
                    toolName = "danger",
                    argumentsJson = """{"v":"note"}""",
                    tainted = false,
                    timestampMillis = eventTimestampMillis - 5L,
                )
            )
            log.append(
                AgentEvent.ApprovalRequested(
                    approvalId = approvalId,
                    runId = runId,
                    callId = "c1",
                    toolName = "danger",
                    argumentsJson = """{"v":"note"}""",
                    reason = "Allow tool 'danger'",
                    tainted = false,
                    timestampMillis = eventTimestampMillis - 2L,
                )
            )
            log.append(AgentEvent.RunPaused(runId, approvalId, eventTimestampMillis))
        }
    }

    private fun simpleTool(
        name: String,
        risk: ToolRisk = ToolRisk.ReadOnly,
        requiresApproval: Boolean = risk == ToolRisk.Destructive,
        counter: AtomicInteger = AtomicInteger(0),
        onExecute: (suspend (String, ToolCallContext) -> ToolExecutionResult)? = null,
    ): AgentTool<String> =
        object : AgentTool<String> {
            override val name: String = name
            override val description: String = "Test tool $name"
            override val parameters =
                Schemas.objectOf<String> {
                    field("v", { it }, Schemas.string())
                    construct { m -> m["v"] as String }
                }
            override val risk: ToolRisk = risk
            override val requiresApproval: Boolean = requiresApproval

            override suspend fun execute(
                args: String,
                context: ToolCallContext,
            ): ToolExecutionResult {
                counter.incrementAndGet()
                return onExecute?.invoke(args, context)
                    ?: ToolExecutionResult("ran:$args", provenance = Provenance.Trusted)
            }
        }

    // --- API 30+ lastExit recovery rules (incl. stale UserRequested after reboot) -----------------

    @Test
    fun staleUserRequestedExitOlderThanOpenRunStillResumesAfterRebootOrPowerLoss() {
        TestProcessHost().use { process ->
            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            // Days ago (t = 1_000): user force-stopped the app.
            // Later (t = 50_000): app was used again and a run opened, then phone rebooted/lost
            // power (leaving no new ApplicationExitInfo record, so lastExit is still t = 1_000).
            seedOpenRunningRun(dir, id, eventTimestampMillis = 50_000L, withCompletedStep1 = true)
            process.put(
                LastExitProcessKey,
                FakeProcessExit(
                    ProcessExit(
                        reason = ProcessExitReason.UserRequested,
                        timestampMillis = 1_000L,
                        description = "old force stop from days ago",
                    )
                ),
            )

            val step1Execs = AtomicInteger(0)
            val step1 = simpleTool("step_one", counter = step1Execs)
            val provider = FakeModelProvider(listOf(ModelResponse("resumed after reboot")))
            val started = ConcurrentLinkedQueue<AgentHostEvent.RunStarted>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(listOf(step1)),
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    clock = TestAgentClock(initialMillis = 60_000L),
                )
                .use { host ->
                    host.onRunEvent { _, ev ->
                        if (ev is AgentHostEvent.RunStarted) started += ev
                    }
                    host.recoverOpenRuns()
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }

                    assertEquals("resumed after reboot", host.observe(id).peek()?.streamingText)
                    assertEquals(0, step1Execs.get(), "Already-completed step_one must not re-run")
                    assertTrue(started.any { it.runId == "run_1" && it.resumed })
                    val events = readEvents(dir, id)
                    assertTrue(events.any { it is AgentEvent.RunResumed && it.attempt == 1 })
                    assertTrue(events.last() is AgentEvent.RunFinished)
                }
        }
    }

    @Test
    fun userRequestedExitAtOrAfterLastDurableEventEndsOpenRunAsStopped() {
        for (exitTs in listOf(10_000L, 12_500L)) {
            TestProcessHost().use { process ->
                val (dir, profiles) = createDirectory(tempDir("agent-host-fstop-$exitTs"))
                val id = profiles.single().id
                seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L)
                process.put(
                    LastExitProcessKey,
                    FakeProcessExit(
                        ProcessExit(
                            reason = ProcessExitReason.UserRequested,
                            timestampMillis = exitTs,
                            description = "user force stop",
                        )
                    ),
                )

                val provider = FakeModelProvider(listOf(ModelResponse("must not run")))
                val settled = ConcurrentLinkedQueue<AgentRunStatus>()

                AgentHost(
                        process = process,
                        directory = dir,
                        factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                        scope = process.owner.coroutineScope,
                        io = Dispatchers.IO,
                        clock = TestAgentClock(initialMillis = 20_000L),
                    )
                    .use { host ->
                        host.onRunEvent { _, ev ->
                            if (ev is AgentHostEvent.RunSettled) settled += ev.result.status
                        }
                        host.recoverOpenRuns()
                        awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Stopped }

                        assertTrue(provider.recordedRequests.isEmpty(), "Force-stopped run must not resume")
                        assertEquals(listOf(AgentRunStatus.Stopped), settled.toList())
                        val events = readEvents(dir, id)
                        assertTrue(events.last() is AgentEvent.RunStopped, "exitTs=$exitTs -> ${events.last()}")
                    }
            }
        }
    }

    @Test
    fun crashSignaledAndLowMemoryExitsResumeOpenRunWithoutRepeatingCompletedTools() {
        for (reason in
            listOf(
                ProcessExitReason.Crash,
                ProcessExitReason.Signaled,
                ProcessExitReason.LowMemory,
            )) {
            TestProcessHost().use { process ->
                val (dir, profiles) = createDirectory(tempDir("agent-host-resume-$reason"))
                val id = profiles.single().id
                seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L, withCompletedStep1 = true)
                process.put(
                    LastExitProcessKey,
                    FakeProcessExit(ProcessExit(reason = reason, timestampMillis = 11_000L)),
                )

                val step1Execs = AtomicInteger(0)
                val step1 = simpleTool("step_one", counter = step1Execs)
                val provider = FakeModelProvider(listOf(ModelResponse("recovered-$reason")))

                AgentHost(
                        process = process,
                        directory = dir,
                        factory = {
                            AgentRuntimeConfig(
                                model = "test/m",
                                provider = provider,
                                tools = AgentToolRegistry(listOf(step1)),
                            )
                        },
                        scope = process.owner.coroutineScope,
                        io = Dispatchers.IO,
                        clock = TestAgentClock(initialMillis = 15_000L),
                    )
                    .use { host ->
                        host.recoverOpenRuns()
                        awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }

                        assertEquals("recovered-$reason", host.observe(id).peek()?.streamingText)
                        assertEquals(0, step1Execs.get(), "Completed tool must not re-run for $reason")
                        val events = readEvents(dir, id)
                        assertTrue(events.any { it is AgentEvent.RunResumed && it.attempt == 1 })
                    }
            }
        }
    }

    @Test
    fun r6aResumeCapStillAppliesAcrossRepeatedHostRestarts() {
        val root = tempDir("agent-host-resume-cap")
        val (dir, profiles) = createDirectory(root)
        val id = profiles.single().id
        seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L)

        // Three interrupted resume attempts (attempts 1, 2, 3), each cut off before model returns.
        for (attempt in 1..3) {
            TestProcessHost().use { process ->
                process.put(
                    LastExitProcessKey,
                    FakeProcessExit(ProcessExit(ProcessExitReason.Crash, timestampMillis = 10_000L + attempt * 1000L)),
                )
                val entered = CompletableDeferred<Unit>()
                val provider =
                    FakeModelProvider { _, _ ->
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                val host =
                    AgentHost(
                        process = process,
                        directory = dir,
                        factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                        scope = process.owner.coroutineScope,
                        io = Dispatchers.IO,
                        clock = TestAgentClock(initialMillis = 10_000L + attempt * 1000L),
                    )
                host.recoverOpenRuns()
                awaitCondition { entered.isCompleted }
                // Close without stop(): simulates another crash leaving the run Running.
                host.close()
                awaitCondition {
                    readEvents(dir, id).count { it is AgentEvent.RunResumed } == attempt
                }
            }
        }

        // 4th restart hits the default maxResumes = 3 cap and fails cleanly without calling provider.
        TestProcessHost().use { process ->
            process.put(
                LastExitProcessKey,
                FakeProcessExit(ProcessExit(ProcessExitReason.Crash, timestampMillis = 20_000L)),
            )
            val provider = FakeModelProvider(listOf(ModelResponse("never reached")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    clock = TestAgentClock(initialMillis = 21_000L),
                )
                .use { host ->
                    host.recoverOpenRuns()
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Failed }

                    assertTrue(provider.recordedRequests.isEmpty(), "Cap-hit run must not call provider")
                    val events = readEvents(dir, id)
                    assertTrue(events.last() is AgentEvent.RunFailed)
                    val replayed = AgentReplay.replay(
                        FileAgentEventLog(File(dir.home(id).root, "events.wal"), fsync = false).use { it.readFrom(0L) }
                    )
                    assertEquals(AgentRunStatus.Failed, replayed.status)
                    assertTrue(replayed.pendingToolCalls.isEmpty())
                }
        }
    }

    @Test
    fun waitingForApprovalAlwaysStaysPausedAndResumesWhenApprovalArrives() {
        // Test both API 30+ (newer UserRequested) and API 26-29 (lastExit == null, work Idle).
        val scenarios =
            listOf(
                "api30-user-requested" to
                    ProcessExit(ProcessExitReason.UserRequested, timestampMillis = 15_000L),
                "api26-29-work-idle" to null,
            )
        for ((label, exit) in scenarios) {
            TestProcessHost().use { process ->
                val (dir, profiles) = createDirectory(tempDir("agent-host-apr-$label"))
                val id = profiles.single().id
                seedWaitingForApprovalRun(dir, id, approvalId = "apr_1", eventTimestampMillis = 10_000L)
                process.put(LastExitProcessKey, FakeProcessExit(exit))

                val dangerExecs = AtomicInteger(0)
                val danger = simpleTool("danger", risk = ToolRisk.Destructive, counter = dangerExecs)
                val provider = FakeModelProvider(listOf(ModelResponse("deleted note")))

                AgentHost(
                        process = process,
                        directory = dir,
                        factory = {
                            AgentRuntimeConfig(
                                model = "test/m",
                                provider = provider,
                                tools = AgentToolRegistry(listOf(danger)),
                            )
                        },
                        scope = process.owner.coroutineScope,
                        io = Dispatchers.IO,
                        clock = TestAgentClock(initialMillis = 20_000L),
                    )
                    .use { host ->
                        val settled = ConcurrentLinkedQueue<AgentRunResult>()
                        host.onRunEvent { agentId, ev ->
                            if (agentId == id && ev is AgentHostEvent.RunSettled) settled += ev.result
                        }
                        host.recoverOpenRuns()
                        awaitCondition {
                            host.observe(id).peek()?.status == AgentRunStatus.WaitingForApproval
                        }
                        drainBriefly()
                        assertEquals("apr_1", host.observe(id).peek()?.pendingApproval?.approvalId)
                        // The app learns of the paused approval again, so it can re-offer it.
                        assertEquals(
                            listOf("apr_1"),
                            settled.map { it.pendingApproval?.approvalId },
                            "Recovered approval is re-announced once ($label)",
                        )
                        assertEquals(0, dangerExecs.get(), "Must stay paused ($label)")
                        assertTrue(provider.recordedRequests.isEmpty(), "Must not resume ($label)")
                        assertFalse(readEvents(dir, id).any { it is AgentEvent.RunStopped })

                        // Submitting the approval decision resumes the exact paused run cleanly.
                        host.enqueue(
                            id,
                            InboxEvent.ApprovalDecision(
                                approvalId = "apr_1",
                                approved = true,
                                createdAtMillis = 20_500L,
                            ),
                        )
                        awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                        assertEquals(1, dangerExecs.get())
                        assertEquals("deleted note", host.observe(id).peek()?.streamingText)
                    }
            }
        }
    }

    // --- API 26-29 path (lastExit == null) & raven:recover watchdog lifecycle ---------------------

    @Test
    fun api26To29ForceStopWithIdleRecoverWorkStopsOpenRun() {
        TestProcessHost().use { process ->
            val fakeWork = FakeWork(process)
            process.put(WorkProcessKey, fakeWork)
            process.put(LastExitProcessKey, FakeProcessExit(null))

            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L)

            // Simulate prior process having raven:recover scheduled, then am force-stop clearing it.
            fakeWork.register(AgentHost.RECOVER_WORK_HANDLER) { crow.system.WorkResult.Success }
            fakeWork.enqueue(
                Work(
                    name = AgentHost.RECOVER_WORK_NAME,
                    handler = AgentHost.RECOVER_WORK_HANDLER,
                    schedule = WorkSchedule.Once(delay = AgentHost.RECOVER_DELAY),
                    constraints = Constraints(network = Network.Connected),
                )
            )
            fakeWork.simulateProcessRestart(forceStop = true)
            assertEquals(WorkStatus.Idle, process.work.status(AgentHost.RECOVER_WORK_NAME).peek())

            val provider = FakeModelProvider(listOf(ModelResponse("must not resume")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.recoverOpenRuns()
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Stopped }
                    assertTrue(provider.recordedRequests.isEmpty())
                    assertTrue(readEvents(dir, id).last() is AgentEvent.RunStopped)
                }
        }
    }

    @Test
    fun api26To29CrashWithScheduledRecoverWorkResumesOpenRun() {
        TestProcessHost().use { process ->
            val fakeWork = FakeWork(process)
            process.put(WorkProcessKey, fakeWork)
            process.put(LastExitProcessKey, FakeProcessExit(null))

            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L)

            // Prior process scheduled raven:recover and died via kill -9 (forceStop = false keeps it).
            fakeWork.register(AgentHost.RECOVER_WORK_HANDLER) { crow.system.WorkResult.Success }
            fakeWork.enqueue(
                Work(
                    name = AgentHost.RECOVER_WORK_NAME,
                    handler = AgentHost.RECOVER_WORK_HANDLER,
                    schedule = WorkSchedule.Once(delay = AgentHost.RECOVER_DELAY),
                    constraints = Constraints(network = Network.Connected),
                )
            )
            fakeWork.simulateProcessRestart(forceStop = false)
            assertEquals(WorkStatus.Scheduled, process.work.status(AgentHost.RECOVER_WORK_NAME).peek())

            val provider = FakeModelProvider(listOf(ModelResponse("resumed on api 28")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.recoverOpenRuns()
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("resumed on api 28", host.observe(id).peek()?.streamingText)
                    assertTrue(readEvents(dir, id).any { it is AgentEvent.RunResumed })
                }
        }
    }

    @Test
    fun api26To29RunningRecoverWorkHandlerResumesOpenRun() {
        TestProcessHost().use { process ->
            val fakeWork = FakeWork(process)
            process.put(WorkProcessKey, fakeWork)
            process.put(LastExitProcessKey, FakeProcessExit(null))

            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            seedOpenRunningRun(dir, id, eventTimestampMillis = 10_000L)

            fakeWork.register(AgentHost.RECOVER_WORK_HANDLER) { crow.system.WorkResult.Success }
            fakeWork.enqueue(
                Work(
                    name = AgentHost.RECOVER_WORK_NAME,
                    handler = AgentHost.RECOVER_WORK_HANDLER,
                    schedule = WorkSchedule.Once(delay = AgentHost.RECOVER_DELAY),
                    constraints = Constraints(network = Network.Connected),
                )
            )
            fakeWork.simulateProcessRestart(forceStop = false)

            val provider = FakeModelProvider(listOf(ModelResponse("resumed via work handler")))
            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    // Do not call recoverOpenRuns() directly: let raven:recover fire after 30s so
                    // process.work.status("raven:recover") is WorkStatus.Running when recovery runs.
                    fakeWork.advanceBy(AgentHost.RECOVER_DELAY)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("resumed via work handler", host.observe(id).peek()?.streamingText)
                    // Once idle again, raven:recover is cancelled back to Idle.
                    assertEquals(WorkStatus.Idle, process.work.status(AgentHost.RECOVER_WORK_NAME).peek())
                }
        }
    }

    @Test
    fun recoverWorkStaysScheduledWhileAnyAgentIsRunningAndCancelsWhenIdle() {
        TestProcessHost().use { process ->
            val fakeWork = assertIs<FakeWork>(process.work)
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
                    factory = { agentId ->
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = if (agentId == huginn) huginnProvider else muninnProvider,
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    assertEquals(WorkStatus.Idle, process.work.status(AgentHost.RECOVER_WORK_NAME).peek())

                    host.enqueue(huginn, InboxEvent.UserMessage("h1", "go", createdAtMillis = 1L))
                    host.enqueue(muninn, InboxEvent.UserMessage("m1", "go", createdAtMillis = 2L))
                    awaitCondition { huginnEntered.isCompleted && muninnEntered.isCompleted }

                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.RECOVER_WORK_NAME).peek(),
                    )
                    val scheduled =
                        assertNotNull(fakeWork.pendingWork.firstOrNull { it.name == AgentHost.RECOVER_WORK_NAME })
                    assertEquals(WorkSchedule.Once(delay = 30.seconds), scheduled.schedule)
                    assertEquals(Constraints(network = Network.Connected), scheduled.constraints)

                    // Advancing 30s while runs are still active keeps raven:recover scheduled.
                    fakeWork.advanceBy(30.seconds)
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.RECOVER_WORK_NAME).peek(),
                    )

                    // Finishing one agent keeps raven:recover scheduled because the other is still running.
                    huginnRelease.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.RECOVER_WORK_NAME).peek(),
                    )

                    // Finishing the last running agent cancels raven:recover immediately.
                    muninnRelease.complete(Unit)
                    awaitCondition { host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals(
                        WorkStatus.Idle,
                        process.work.status(AgentHost.RECOVER_WORK_NAME).peek(),
                    )
                }
        }
    }

    // --- Thermal gating (Severe -> 15m Work defer, Critical+ -> pause until cooler) ---------------

    @Test
    fun severeThermalDefersBackgroundWakesBy15MinutesWhileInteractiveStillRuns() {
        TestProcessHost().use { process ->
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.Severe)
            val fakeWork = FakeWork(process)
            process.put(PowerProcessKey, fakePower)
            process.put(WorkProcessKey, fakeWork)

            val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
            val huginn = profiles[0].id
            val muninn = profiles[1].id

            val provider = FakeModelProvider { req, _ ->
                val last = req.messages.last().content
                ModelResponse("reply:$last")
            }
            val deferredEvents = ConcurrentLinkedQueue<Pair<String, AgentDeferReason>>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { agentId, ev ->
                        if (ev is AgentHostEvent.WakeDeferred) {
                            deferredEvents += agentId to ev.reason
                        }
                    }

                    // Background timer wake on Huginn is deferred via Work(Once(delay = 15.minutes)).
                    host.enqueue(
                        huginn,
                        InboxEvent.TimerFired(
                            timerId = "t1",
                            label = "Daily brief",
                            payload = "Summarize news",
                            createdAtMillis = 100L,
                        ),
                    )
                    awaitCondition {
                        process.work.status(AgentHost.deferWorkName(huginn)).peek() == WorkStatus.Scheduled
                    }
                    drainBriefly()
                    assertTrue(provider.recordedRequests.isEmpty(), "Background wake must defer at Severe")
                    assertTrue((huginn to AgentDeferReason.ThermalSevere) in deferredEvents)
                    val deferJob =
                        assertNotNull(
                            fakeWork.pendingWork.firstOrNull { it.name == AgentHost.deferWorkName(huginn) }
                        )
                    assertEquals(WorkSchedule.Once(delay = 15.minutes), deferJob.schedule)

                    // Interactive UserMessage on Muninn STILL runs immediately during Severe!
                    host.enqueue(
                        muninn,
                        InboxEvent.UserMessage("u1", "hi now", createdAtMillis = 101L),
                    )
                    awaitCondition { host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("reply:hi now", host.observe(muninn).peek()?.streamingText)

                    // If device is still Severe at 15 minutes, the deferred Work retries without running.
                    fakeWork.advanceBy(15.minutes)
                    drainBriefly()
                    assertEquals(1, provider.recordedRequests.size, "Still Severe: background wake retries")
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.deferWorkName(huginn)).peek(),
                    )

                    // Cool down below Severe and advance past backoff -> deferred timer runs cleanly.
                    fakePower.setThermalStatus(ThermalStatus.Moderate)
                    fakeWork.advanceBy(1.minutes)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertTrue(
                        host.observe(huginn).peek()?.streamingText?.contains("Daily brief") == true
                    )
                }
        }
    }

    @Test
    fun aDeferredWakeKeepsItsWorkRunningUntilTheRunSettles() {
        TestProcessHost().use { process ->
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.Severe)
            val fakeWork = FakeWork(process)
            process.put(PowerProcessKey, fakePower)
            process.put(WorkProcessKey, fakeWork)

            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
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
                )
                .use { host ->
                    host.enqueue(
                        id,
                        InboxEvent.TimerFired("t1", "Daily brief", "Summarize", createdAtMillis = 100L),
                    )
                    awaitCondition {
                        process.work.status(AgentHost.deferWorkName(id)).peek() == WorkStatus.Scheduled
                    }

                    fakePower.setThermalStatus(ThermalStatus.Moderate)
                    fakeWork.advanceBy(15.minutes)
                    awaitCondition { provider.recordedRequests.isNotEmpty() }
                    drainBriefly()
                    // The OS only keeps the process for the run while its job is running.
                    assertEquals(WorkStatus.Running, process.work.status(AgentHost.deferWorkName(id)).peek())

                    release.complete(Unit)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    awaitCondition {
                        process.work.status(AgentHost.deferWorkName(id)).peek() == WorkStatus.Idle
                    }
                }
        }
    }

    @Test
    fun criticalThermalHoldsBackgroundWakesUntilCoolerButLetsAStartedRunFinish() {
        TestProcessHost().use { process ->
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.None)
            val fakeWork = FakeWork(process)
            process.put(PowerProcessKey, fakePower)
            process.put(WorkProcessKey, fakeWork)

            val (dir, profiles) = createDirectory(names = arrayOf("Huginn", "Muninn"))
            val huginn = profiles[0].id
            val muninn = profiles[1].id

            val bgTurn1Entered = CompletableDeferred<Unit>()
            val releaseTurn1 = CompletableDeferred<Unit>()
            val bgCalls = AtomicInteger(0)
            val huginnProvider =
                FakeModelProvider { _, _ ->
                    when (bgCalls.incrementAndGet()) {
                        1 -> {
                            bgTurn1Entered.complete(Unit)
                            releaseTurn1.await()
                            ModelResponse("digest done")
                        }
                        else -> ModelResponse("second digest after cool")
                    }
                }
            val muninnProvider = FakeModelProvider(listOf(ModelResponse("interactive during critical")))
            val deferredEvents = ConcurrentLinkedQueue<Pair<String, AgentDeferReason>>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { agentId ->
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = if (agentId == huginn) huginnProvider else muninnProvider,
                        )
                    },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { agentId, ev ->
                        if (ev is AgentHostEvent.WakeDeferred) {
                            deferredEvents += agentId to ev.reason
                        }
                    }

                    // A background run on Huginn starts while cool.
                    host.enqueue(huginn, timer("t1", "Build digest", createdAtMillis = 100L))
                    awaitCondition { bgTurn1Entered.isCompleted }

                    // Critical: the started run is NOT cancelled. Cancelling it would make it resume
                    // like a crash and spend its resume budget on a pause.
                    fakePower.setThermalStatus(ThermalStatus.Critical)
                    drainBriefly()
                    releaseTurn1.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("digest done", host.observe(huginn).peek()?.streamingText)
                    val afterRun1 = readEvents(dir, huginn)
                    assertFalse(afterRun1.any { it is AgentEvent.RunResumed }, "$afterRun1")
                    assertFalse(afterRun1.any { it is AgentEvent.RunStopped }, "$afterRun1")

                    // A new background wake during Critical waits.
                    host.enqueue(huginn, timer("t2", "Build digest again", createdAtMillis = 150L))
                    drainBriefly()
                    assertTrue((huginn to AgentDeferReason.ThermalCritical) in deferredEvents)
                    assertEquals(1, bgCalls.get())

                    // Interactive UserMessage on Muninn still runs at Critical.
                    host.enqueue(
                        muninn,
                        InboxEvent.UserMessage("u1", "urgent", createdAtMillis = 200L),
                    )
                    awaitCondition { host.observe(muninn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("interactive during critical", host.observe(muninn).peek()?.streamingText)

                    // Emergency keeps it waiting.
                    fakePower.setThermalStatus(ThermalStatus.Emergency)
                    drainBriefly()
                    assertEquals(1, bgCalls.get())

                    // Cooling to Moderate runs the held wake.
                    fakePower.setThermalStatus(ThermalStatus.Moderate)
                    awaitCondition { bgCalls.get() == 2 && host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("second digest after cool", host.observe(huginn).peek()?.streamingText)
                }
        }
    }

    @Test
    fun criticalThermalCancelsAQueuedBackgroundTurnButNotTheInteractiveRunAhead() {
        TestProcessHost().use { process ->
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.None)
            process.put(PowerProcessKey, fakePower)
            process.put(WorkProcessKey, FakeWork(process))

            val (dir, profiles) = createDirectory(names = arrayOf("Huginn"))
            val huginn = profiles[0].id
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val provider =
                FakeModelProvider { _, _ ->
                    entered.complete(Unit)
                    release.await()
                    ModelResponse("answered")
                }
            val deferredEvents = ConcurrentLinkedQueue<Pair<String, AgentDeferReason>>()

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.onRunEvent { agentId, ev ->
                        if (ev is AgentHostEvent.WakeDeferred) deferredEvents += agentId to ev.reason
                    }
                    host.enqueue(huginn, InboxEvent.UserMessage("u1", "hi", createdAtMillis = 100L))
                    awaitCondition { entered.isCompleted }
                    // A background wake queues behind the interactive run.
                    host.wake(huginn)

                    fakePower.setThermalStatus(ThermalStatus.Critical)
                    awaitCondition { (huginn to AgentDeferReason.ThermalCritical) in deferredEvents }

                    // The interactive run ahead of it was not touched.
                    release.complete(Unit)
                    awaitCondition { host.observe(huginn).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("answered", host.observe(huginn).peek()?.streamingText)
                    assertFalse(readEvents(dir, huginn).any { it is AgentEvent.RunResumed })
                }
        }
    }

    @Test
    fun coolingFromCriticalToSevereHandsPausedBackgroundWakeTo15MinuteDeferral() {
        TestProcessHost().use { process ->
            val fakePower = FakePower(initialThermalStatus = ThermalStatus.Critical)
            val fakeWork = FakeWork(process)
            process.put(PowerProcessKey, fakePower)
            process.put(WorkProcessKey, fakeWork)

            val (dir, profiles) = createDirectory()
            val id = profiles.single().id
            val provider = FakeModelProvider(listOf(ModelResponse("ran after cooling")))

            AgentHost(
                    process = process,
                    directory = dir,
                    factory = { AgentRuntimeConfig(model = "test/m", provider = provider) },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                )
                .use { host ->
                    host.enqueue(
                        id,
                        InboxEvent.ExternalEvent(
                            id = "ext1",
                            source = "webhook",
                            text = "ping",
                            createdAtMillis = 100L,
                        ),
                    )
                    drainBriefly()
                    assertTrue(provider.recordedRequests.isEmpty())
                    assertEquals(WorkStatus.Idle, process.work.status(AgentHost.deferWorkName(id)).peek())

                    // Cooling to Severe should defer via 15m Work, NOT run immediately.
                    fakePower.setThermalStatus(ThermalStatus.Severe)
                    flush()
                    assertTrue(provider.recordedRequests.isEmpty())
                    assertEquals(
                        WorkStatus.Scheduled,
                        process.work.status(AgentHost.deferWorkName(id)).peek(),
                    )

                    // Cooling to Light and advancing 15 minutes executes the deferred event.
                    fakePower.setThermalStatus(ThermalStatus.Light)
                    fakeWork.advanceBy(15.minutes)
                    awaitCondition { host.observe(id).peek()?.status == AgentRunStatus.Completed }
                    assertEquals("ran after cooling", host.observe(id).peek()?.streamingText)
                }
        }
    }
}
