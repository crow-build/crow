package crow.agent

import crow.schema.Schemas
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit, codec backward-compatibility, and randomized property tests for R7a1 capabilities, phone
 * pool gating, [FileScopeStore], and live precedence in [AgentRunner] (`RAVEN-R7.md` §§2, 4, 8).
 */
class AgentCapabilitiesTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private val emptySchema = Schemas.objectOf<Unit> { construct {} }

    private fun probeTool(
        name: String,
        risk: ToolRisk,
        capabilities: Set<Capability>,
        requiresApproval: Boolean = risk == ToolRisk.Destructive,
        outputProvenance: Provenance = Provenance.Trusted,
        onExecute: (() -> Unit)? = null,
    ): Pair<AgentTool<Unit>, AtomicInteger> {
        val runs = AtomicInteger(0)
        val tool =
            object : AgentTool<Unit> {
                override val name: String = name
                override val description: String = "Test tool $name"
                override val parameters = emptySchema
                override val risk: ToolRisk = risk
                override val requiresApproval: Boolean = requiresApproval
                override val requiredCapabilities: Set<Capability> = capabilities

                override suspend fun execute(
                    args: Unit,
                    context: ToolCallContext,
                ): ToolExecutionResult {
                    runs.incrementAndGet()
                    onExecute?.invoke()
                    return ToolExecutionResult("ok:$name", provenance = outputProvenance)
                }
            }
        return tool to runs
    }

    private fun callTurn(vararg calls: Pair<String, String>): ModelResponse =
        ModelResponse(
            text = "",
            toolCalls = calls.map { (id, name) -> ModelToolCall(id, name, "{}") },
        )

    // --- FileScopeStore -----------------------------------------------------------------------

    @Test
    fun fileScopeStoreDefaultsToAskAndPersistsAtomically() {
        val dir = tempDir("crow-scope-store")
        val file = File(dir, "scopes.json")

        val store = FileScopeStore(file)
        // Construction performs zero disk I/O.
        assertFalse(file.exists())
        assertEquals(CapabilityGrantState.Ask, store.grantState("huginn", Capability.Timers))
        assertEquals(emptyMap(), store.agentScopes("huginn"))
        assertFalse(file.exists())

        store.setGrantState("huginn", Capability.Timers, CapabilityGrantState.Allowed)
        store.setGrantState("huginn", Capability.WorkspaceShell, CapabilityGrantState.Denied)
        assertTrue(file.isFile)

        val reloaded = FileScopeStore(file)
        assertEquals(CapabilityGrantState.Allowed, reloaded.grantState("huginn", Capability.Timers))
        assertEquals(CapabilityGrantState.Denied, reloaded.grantState("huginn", Capability.WorkspaceShell))
        assertEquals(CapabilityGrantState.Ask, reloaded.grantState("huginn", Capability.Vault))
        assertEquals(
            mapOf(
                Capability.Timers to CapabilityGrantState.Allowed,
                Capability.WorkspaceShell to CapabilityGrantState.Denied,
            ),
            reloaded.agentScopes("huginn"),
        )

        reloaded.setAgentScopes("shopping", mapOf(Capability.WorkspaceRead to CapabilityGrantState.Allowed))
        reloaded.deleteAgent("huginn")

        val afterDelete = FileScopeStore(file)
        assertEquals(emptyMap(), afterDelete.agentScopes("huginn"))
        assertEquals(CapabilityGrantState.Ask, afterDelete.grantState("huginn", Capability.Timers))
        assertEquals(
            CapabilityGrantState.Allowed,
            afterDelete.grantState("shopping", Capability.WorkspaceRead),
        )
    }

    @Test
    fun fileScopeStoreFailsClosedOnCorruptAndUnknownEntries() {
        val dir = tempDir("crow-scope-corrupt")
        val corrupt = File(dir, "corrupt.json").apply { writeText("{not valid json") }
        val corruptStore = FileScopeStore(corrupt)
        assertEquals(CapabilityGrantState.Ask, corruptStore.grantState("huginn", Capability.WorkspaceWrite))
        // The unreadable bytes survive the next write for diagnosis.
        corruptStore.setGrantState("huginn", Capability.Timers, CapabilityGrantState.Denied)
        assertEquals("{not valid json", File(dir, "corrupt.json.corrupt").readText())
        assertEquals(CapabilityGrantState.Denied, FileScopeStore(corrupt).grantState("huginn", Capability.Timers))

        val forward =
            File(dir, "forward.json").apply {
                writeText(
                    """{"version":1,"agents":{"huginn":{"WorkspaceRead":"Allowed","FutureCap":"Allowed","Timers":"UnknownState"}}}"""
                )
            }
        val forwardStore = FileScopeStore(forward)
        assertEquals(CapabilityGrantState.Allowed, forwardStore.grantState("huginn", Capability.WorkspaceRead))
        assertEquals(CapabilityGrantState.Ask, forwardStore.grantState("huginn", Capability.Timers))
    }

    @Test
    fun seedingNeverOverwritesScopesAlreadySet() {
        val dir = tempDir("crow-scope-seed")
        val stores = listOf(InMemoryScopeStore(), FileScopeStore(File(dir, "scopes.json")))
        val strict = mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Ask)
        val simple = mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Allowed)
        for (store in stores) {
            store.setAgentScopes("shopping", strict)
            assertFalse(store.setAgentScopesIfAbsent("shopping", simple))
            assertEquals(strict, store.agentScopes("shopping"))

            assertTrue(store.setAgentScopesIfAbsent("notes", simple))
            assertFalse(store.setAgentScopesIfAbsent("notes", strict))
            assertEquals(simple, store.agentScopes("notes"))
        }
        assertEquals(strict, FileScopeStore(File(dir, "scopes.json")).agentScopes("shopping"))
    }

    // --- Built-in tool capability declarations & callCapabilities -----------------------------

    @Test
    fun builtInToolsDeclareExpectedCapabilities() {
        val dir = tempDir("crow-builtin-caps")
        val ws = WorkspaceTools(root = dir, shell = true).all().associateBy { it.name }
        assertEquals(setOf(Capability.WorkspaceRead), ws.getValue("read").requiredCapabilities)
        assertEquals(setOf(Capability.WorkspaceRead), ws.getValue("glob").requiredCapabilities)
        assertEquals(setOf(Capability.WorkspaceRead), ws.getValue("grep").requiredCapabilities)
        assertEquals(setOf(Capability.WorkspaceWrite), ws.getValue("write").requiredCapabilities)
        assertEquals(setOf(Capability.WorkspaceWrite), ws.getValue("edit").requiredCapabilities)
        assertEquals(setOf(Capability.WorkspaceShell), ws.getValue("sh").requiredCapabilities)

        val timers = TimerTools(agentId = "huginn", store = FileTimerStore(AgentDirectory(dir))).all().associateBy { it.name }
        assertEquals(setOf(Capability.Timers), timers.getValue("set_timer").requiredCapabilities)
        assertEquals(setOf(Capability.Timers), timers.getValue("list_timers").requiredCapabilities)
        assertEquals(setOf(Capability.Timers), timers.getValue("cancel_timer").requiredCapabilities)
    }

    @Test
    fun argumentDependentCallCapabilitiesAreEnforced() = runBlocking {
        data class Args(val useLocation: Boolean)

        val runs = AtomicInteger(0)
        val dynamicTool =
            object : AgentTool<Args> {
                override val name = "weather"
                override val description = "Gets weather"
                override val risk = ToolRisk.ReadOnly
                override val requiredCapabilities = emptySet<Capability>()
                override val parameters =
                    Schemas.objectOf<Args> {
                        field("use_location", Args::useLocation, Schemas.boolean().default(false), required = false)
                        construct { m -> Args(m["use_location"] as Boolean) }
                    }

                override fun callCapabilities(args: Args): Set<Capability> =
                    if (args.useLocation) setOf(Capability.Location) else emptySet()

                override suspend fun execute(args: Args, context: ToolCallContext): ToolExecutionResult {
                    runs.incrementAndGet()
                    return ToolExecutionResult("sunny", provenance = Provenance.Trusted)
                }
            }

        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Allowed)))
        var pool = PhonePoolState.Default // Location is NOT in pool.
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls =
                            listOf(
                                ModelToolCall("c1", "weather", """{"use_location":false}"""),
                                ModelToolCall("c2", "weather", """{"use_location":true}"""),
                            ),
                    ),
                    ModelResponse(text = "Done."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(dynamicTool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool },
            )
        runner.sendUserMessage("weather?")
        val paused = runner.runPending()
        // c1 ran without Location; c2 paused for PhonePoolMissing(Location).
        assertEquals(1, runs.get())
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
        assertEquals(setOf(Capability.Location), pending.missingCapabilities)

        pool = PhonePoolState(PhonePoolState.NO_OS_GATE + Capability.Location)
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(2, runs.get())
    }

    // --- Codec round-trip & legacy log backward compatibility ---------------------------------

    @Test
    fun codecRoundTripsNewEventsAndReadsLegacyLogsWithoutNewFields() {
        val dir = tempDir("crow-codec-r7a1")
        val walFile = File(dir, "events.wal")
        val inboxDir = File(dir, "inbox")

        // 1. Round-trip new event and new fields through FileAgentEventLog and FileAgentInbox.
        val expectedReq =
            AgentEvent.ApprovalRequested(
                approvalId = "apr_1",
                runId = "run_1",
                callId = "c1",
                toolName = "locate",
                argumentsJson = "{}",
                reason = "Grant device permission",
                tainted = false,
                timestampMillis = 100L,
                kind = ApprovalKind.PhonePoolMissing,
                missingCapabilities = setOf(Capability.Location, Capability.Contacts),
            )
        val expectedGrant =
            AgentEvent.CapabilityGranted(
                runId = "run_1",
                capability = Capability.Timers,
                duration = GrantDuration.ForThisTask,
                timestampMillis = 200L,
            )
        val expectedDecision =
            InboxEvent.ApprovalDecision(
                approvalId = "apr_1",
                approved = true,
                note = "ok",
                createdAtMillis = 250L,
                grantDuration = GrantDuration.Always,
            )

        FileAgentEventLog(walFile, fsync = false).use { log ->
            log.append(expectedReq)
            log.append(expectedGrant)
        }
        FileAgentEventLog(walFile, fsync = false).use { log ->
            val events = log.readFrom(0L).map { it.event }
            assertEquals(listOf(expectedReq, expectedGrant), events)
        }

        FileAgentInbox(inboxDir, fsync = false).use { inbox ->
            inbox.enqueue(expectedDecision)
        }
        FileAgentInbox(inboxDir, fsync = false).use { inbox ->
            assertEquals(listOf(expectedDecision), inbox.pending().map { it.event })
        }

        // 2. Legacy pre-R7a1 records lacking kind, missingCapabilities, and grantDuration.
        val legacyApprovalJson =
            """{"type":"approval_requested","approvalId":"apr_old","runId":"run_1","callId":"c1","toolName":"sh","argumentsJson":"{}","reason":"Run sh","tainted":true,"ts":42}"""
        val decodedApproval = AgentJsonCodec.decodeEvent(legacyApprovalJson) as AgentEvent.ApprovalRequested
        assertEquals(ApprovalKind.Action, decodedApproval.kind)
        assertEquals(emptySet(), decodedApproval.missingCapabilities)
        assertEquals("apr_old", decodedApproval.approvalId)
        assertTrue(decodedApproval.tainted)

        val legacyDecisionJson =
            """{"type":"approval_decision","approvalId":"apr_old","approved":true,"note":null,"ts":55}"""
        val decodedDecision =
            FileAgentInbox.decodeInboxEvent(legacyDecisionJson) as InboxEvent.ApprovalDecision
        assertEquals(GrantDuration.Once, decodedDecision.grantDuration)
        assertTrue(decodedDecision.approved)

        // 3. Also verify a legacy CRC32-framed WAL file on disk reads cleanly.
        val legacyWal = File(dir, "legacy.wal")
        writeRawWal(legacyWal, listOf(1L to legacyApprovalJson))
        FileAgentEventLog(legacyWal, fsync = false).use { log ->
            val entries = log.readFrom(0L)
            assertEquals(1, entries.size)
            assertEquals(decodedApproval, entries[0].event)
        }
    }

    private fun writeRawWal(file: File, records: List<Pair<Long, String>>) {
        val header = ByteBuffer.allocate(8)
        header.put('C'.code.toByte())
        header.put('A'.code.toByte())
        header.put('L'.code.toByte())
        header.put('G'.code.toByte())
        header.putInt(1)
        val out = java.io.ByteArrayOutputStream()
        out.write(header.array())
        for ((seq, json) in records) {
            val payload = json.toByteArray(Charsets.UTF_8)
            val crc = FileAgentEventLog.computeCrc32(seq, payload)
            val frame = ByteBuffer.allocate(16 + payload.size)
            frame.putLong(seq)
            frame.putInt(payload.size)
            frame.putInt(crc)
            frame.put(payload)
            out.write(frame.array())
        }
        file.writeBytes(out.toByteArray())
    }

    // --- Precedence, grants, mid-run revoke, kill-resume --------------------------------------

    @Test
    fun deniedCapabilityOmittedFromToolsAndRefusedEvenIfMissingFromPool() = runBlocking {
        val (locTool, locRuns) = probeTool("locate", ToolRisk.ReadOnly, setOf(Capability.Location))
        val (readTool, readRuns) = probeTool("read_note", ToolRisk.ReadOnly, setOf(Capability.WorkspaceRead))
        val scopes =
            InMemoryScopeStore(
                mapOf(
                    "a1" to
                        mapOf(
                            Capability.Location to CapabilityGrantState.Denied,
                            Capability.WorkspaceRead to CapabilityGrantState.Allowed,
                        )
                )
            )
        val provider =
            FakeModelProvider(
                listOf(
                    // Model tries to call the omitted/denied tool anyway.
                    callTurn("c1" to "locate", "c2" to "read_note"),
                    ModelResponse(text = "Done."),
                )
            )
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(locTool, readTool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default }, // Location is also missing from pool!
            )
        runner.sendUserMessage("where am I?")
        val result = runner.runPending()
        assertEquals(AgentRunStatus.Completed, result.status)
        assertEquals(0, locRuns.get())
        assertEquals(1, readRuns.get())
        // Denied tool was omitted from ModelRequest.tools.
        assertEquals(listOf("read_note"), provider.recordedRequests[0].tools.map { it.name })
        // Zero approval prompts; trusted error returned to model.
        assertTrue(log.readFrom(0L).none { it.event is AgentEvent.ApprovalRequested })
        val locResult =
            log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>().first { it.callId == "c1" }
        assertTrue(locResult.isError)
        assertEquals(Provenance.Trusted, locResult.provenance)
        assertTrue(locResult.output.contains("Location"))
    }

    @Test
    fun phonePoolMissingFailsClosedIfStillMissingAfterApprove() = runBlocking {
        val (locTool, locRuns) = probeTool("locate", ToolRisk.ReadOnly, setOf(Capability.Location))
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Location to CapabilityGrantState.Ask)))
        val provider =
            FakeModelProvider(
                listOf(
                    callTurn("c1" to "locate"),
                    ModelResponse(text = "No location."),
                )
            )
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "test/m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(locTool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default }, // Location stays missing!
            )
        runner.sendUserMessage("find me")
        val paused = runner.runPending()
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
        assertEquals(setOf(Capability.Location), pending.missingCapabilities)

        // Caller claims approved=true + Always without actually granting Location in the phone pool.
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(0, locRuns.get())
        // Scope store must NOT be upgraded when the OS permission was never granted.
        assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.Location))
        assertTrue(log.readFrom(0L).none { it.event is AgentEvent.CapabilityGranted })
    }

    @Test
    fun forThisTaskSurvivesKillResumeAndExpiresWhenRunEnds() = runBlocking {
        val dir = tempDir("crow-task-grant")
        val walFile = File(dir, "events.wal")
        val inboxDir = File(dir, "inbox")
        val scopeFile = File(dir, "scopes.json")
        val clock = TestAgentClock()

        val (timerTool, runs) = probeTool("set_timer", ToolRisk.SideEffect, setOf(Capability.Timers))
        val scopes = FileScopeStore(scopeFile)
        // Timers starts as Ask.

        // Run 1, turn 1: call c1 -> pauses with ScopeGrant.
        val provider1 =
            FakeModelProvider(
                listOf(
                    callTurn("c1" to "set_timer"),
                )
            )
        FileAgentEventLog(walFile, fsync = false).use { log ->
            FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                val runner =
                    AgentRunner(
                        agentId = "a1",
                        model = "m",
                        systemPrompt = "",
                        provider = provider1,
                        tools = AgentToolRegistry(listOf(timerTool)),
                        eventLog = log,
                        inbox = inbox,
                        clock = clock,
                        scopeStore = scopes,
                        phonePool = { PhonePoolState.Default },
                    )
                runner.sendUserMessage("set two timers")
                val paused = runner.runPending()
                assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
                val pending = assertNotNull(paused.pendingApproval)
                assertEquals(ApprovalKind.ScopeGrant, pending.kind)
                assertEquals(setOf(Capability.Timers), pending.missingCapabilities)
                runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.ForThisTask)
            }
        }

        // Simulate kill -9 after approval enqueued, then resume with a fresh runner that completes
        // c1, runs c2 without asking again, and crashes before the final model turn.
        FileAgentEventLog(walFile, fsync = false).use { log ->
            FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                val failingAfterC2 =
                    object : ModelProvider {
                        override val providerId = "fake"
                        override val endpoint = "fake://test"
                        private var turn = 0

                        override fun formatWirePayload(request: ModelRequest): String =
                            OpenRouterProvider.buildRequestJson(request, stream = true)

                        override suspend fun complete(
                            request: ModelRequest,
                            onStream: ((ModelStreamEvent) -> Unit)?,
                        ): ModelResponse {
                            turn++
                            if (turn == 1) return callTurn("c2" to "set_timer")
                            throw kotlinx.coroutines.CancellationException("simulated kill -9")
                        }
                    }
                val r2 =
                    AgentRunner(
                        agentId = "a1",
                        model = "m",
                        systemPrompt = "",
                        provider = failingAfterC2,
                        tools = AgentToolRegistry(listOf(timerTool)),
                        eventLog = log,
                        inbox = inbox,
                        clock = clock,
                        scopeStore = FileScopeStore(scopeFile),
                        phonePool = { PhonePoolState.Default },
                    )
                val killed = runCatching { r2.runPending() }
                assertTrue(killed.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                // c1 and c2 both ran with ZERO extra prompt, and run_1 is still Running (killed before final turn).
                assertEquals(2, runs.get())
                val midReplay = AgentReplay.replay(log)
                assertEquals(AgentRunStatus.Running, midReplay.status)
                assertEquals(setOf(Capability.Timers), midReplay.taskGrantedCapabilities)
            }
        }

        // Fresh process resumes run_1 after kill -9: emits c3 and finishes.
        FileAgentEventLog(walFile, fsync = false).use { log ->
            FileAgentInbox(inboxDir, fsync = false).use { inbox ->
                val provider3 =
                    FakeModelProvider(
                        listOf(
                            callTurn("c3" to "set_timer"),
                            ModelResponse(text = "All three timers set."),
                        )
                    )
                val runner =
                    AgentRunner(
                        agentId = "a1",
                        model = "m",
                        systemPrompt = "",
                        provider = provider3,
                        tools = AgentToolRegistry(listOf(timerTool)),
                        eventLog = log,
                        inbox = inbox,
                        clock = clock,
                        scopeStore = FileScopeStore(scopeFile),
                        phonePool = { PhonePoolState.Default },
                    )
                val done = runner.runPending()
                assertEquals(AgentRunStatus.Completed, done.status)
                assertEquals(3, runs.get())
                // ForThisTask never persisted into scopes.json and expired on RunFinished.
                assertEquals(CapabilityGrantState.Ask, FileScopeStore(scopeFile).grantState("a1", Capability.Timers))
                assertEquals(emptySet(), AgentReplay.replay(log).taskGrantedCapabilities)

                // Run 2 starts fresh: Timers must ask again!
                val provider4 = FakeModelProvider(listOf(callTurn("c4" to "set_timer")))
                val runner2 =
                    AgentRunner(
                        agentId = "a1",
                        model = "m",
                        systemPrompt = "",
                        provider = provider4,
                        tools = AgentToolRegistry(listOf(timerTool)),
                        eventLog = log,
                        inbox = inbox,
                        clock = clock,
                        scopeStore = FileScopeStore(scopeFile),
                        phonePool = { PhonePoolState.Default },
                    )
                runner2.sendUserMessage("another timer", id = "msg_2")
                val run2Paused = runner2.runPending()
                assertEquals(AgentRunStatus.WaitingForApproval, run2Paused.status)
                assertEquals(ApprovalKind.ScopeGrant, run2Paused.pendingApproval?.kind)
                assertEquals(3, runs.get())
            }
        }
    }

    @Test
    fun alwaysPersistsToScopeStoreAcrossRuns() = runBlocking {
        val dir = tempDir("crow-always-grant")
        val scopeFile = File(dir, "scopes.json")
        val scopes = FileScopeStore(scopeFile)
        val (timerTool, runs) = probeTool("set_timer", ToolRisk.SideEffect, setOf(Capability.Timers))
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider =
            FakeModelProvider(
                listOf(
                    callTurn("c1" to "set_timer"),
                    ModelResponse(text = "Done 1."),
                    callTurn("c2" to "set_timer"),
                    ModelResponse(text = "Done 2."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(timerTool)),
                eventLog = log,
                inbox = inbox,
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )
        runner.sendUserMessage("first")
        val paused = runner.runPending()
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.ScopeGrant, pending.kind)
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val r1 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, r1.status)
        assertEquals(1, runs.get())
        assertEquals(CapabilityGrantState.Allowed, FileScopeStore(scopeFile).grantState("a1", Capability.Timers))

        // Second run executes immediately without asking.
        runner.sendUserMessage("second")
        val r2 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, r2.status)
        assertEquals(2, runs.get())
    }

    @Test
    fun taintedRunAndAlwaysAskToolRefuseForThisTaskAndAlwaysAtHarnessLevel() = runBlocking {
        val (writeTool, writeRuns) = probeTool("write", ToolRisk.SideEffect, setOf(Capability.WorkspaceWrite))
        val (shellTool, shellRuns) =
            probeTool("sh", ToolRisk.Destructive, setOf(Capability.WorkspaceShell), requiresApproval = true)
        val (readTool, readRuns) = probeTool("read", ToolRisk.ReadOnly, setOf(Capability.WorkspaceRead))

        // 1. Always-ask tool (clean run) refuses ForThisTask and Always.
        for (duration in listOf(GrantDuration.ForThisTask, GrantDuration.Always)) {
            val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.WorkspaceShell to CapabilityGrantState.Ask)))
            val log = InMemoryAgentEventLog()
            val runner =
                AgentRunner(
                    agentId = "a1",
                    model = "m",
                    systemPrompt = "",
                    provider = FakeModelProvider(listOf(callTurn("c1" to "sh"), ModelResponse(text = "Stopped."))),
                    tools = AgentToolRegistry(listOf(shellTool)),
                    eventLog = log,
                    inbox = InMemoryAgentInbox(),
                    clock = TestAgentClock(),
                    scopeStore = scopes,
                    phonePool = { PhonePoolState.Default },
                )
            runner.sendUserMessage("run sh")
            val paused = runner.runPending()
            val pending = assertNotNull(paused.pendingApproval)
            assertEquals(ApprovalKind.AlwaysAsk, pending.kind)
            runner.submitApproval(pending.approvalId, approved = true, grantDuration = duration)
            val done = runner.runPending()
            assertEquals(AgentRunStatus.Completed, done.status)
            assertEquals(0, shellRuns.get(), "AlwaysAsk tool must not run on $duration")
            assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.WorkspaceShell))
            assertTrue(log.readFrom(0L).none { it.event is AgentEvent.CapabilityGranted })
        }

        // 2. Tainted run refuses ForThisTask and Always for both SideEffect (Action) and ReadOnly (ScopeGrant).
        for (duration in listOf(GrantDuration.ForThisTask, GrantDuration.Always)) {
            val scopes =
                InMemoryScopeStore(
                    mapOf(
                        "a1" to
                            mapOf(
                                Capability.WorkspaceWrite to CapabilityGrantState.Ask,
                                Capability.WorkspaceRead to CapabilityGrantState.Ask,
                            )
                    )
                )
            val log = InMemoryAgentEventLog()
            val runner =
                AgentRunner(
                    agentId = "a1",
                    model = "m",
                    systemPrompt = "",
                    provider =
                        FakeModelProvider(
                            listOf(
                                callTurn("c1" to "read", "c2" to "write"),
                                ModelResponse(text = "Done."),
                            )
                        ),
                    tools = AgentToolRegistry(listOf(readTool, writeTool)),
                    eventLog = log,
                    inbox = InMemoryAgentInbox(),
                    clock = TestAgentClock(),
                    scopeStore = scopes,
                    phonePool = { PhonePoolState.Default },
                )
            runner.sendUserMessage("untrusted payload", provenance = Provenance.Untrusted)
            // c1 (ReadOnly + Ask + Tainted) -> pauses ScopeGrant with tainted=true.
            val p1 = runner.runPending()
            val apr1 = assertNotNull(p1.pendingApproval)
            assertEquals(ApprovalKind.ScopeGrant, apr1.kind)
            assertTrue(apr1.tainted)
            runner.submitApproval(apr1.approvalId, approved = true, grantDuration = duration)

            // c2 (SideEffect + Ask + Tainted) -> pauses Action with tainted=true.
            val p2 = runner.runPending()
            val apr2 = assertNotNull(p2.pendingApproval)
            assertEquals(ApprovalKind.Action, apr2.kind)
            assertTrue(apr2.tainted)
            runner.submitApproval(apr2.approvalId, approved = true, grantDuration = duration)

            val done = runner.runPending()
            assertEquals(AgentRunStatus.Completed, done.status)
            assertEquals(0, readRuns.get(), "Tainted ReadOnly ScopeGrant must refuse $duration")
            assertEquals(0, writeRuns.get(), "Tainted SideEffect Action must refuse $duration")
            assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.WorkspaceRead))
            assertEquals(CapabilityGrantState.Ask, scopes.grantState("a1", Capability.WorkspaceWrite))
            assertTrue(log.readFrom(0L).none { it.event is AgentEvent.CapabilityGranted })
        }
    }

    @Test
    fun midRunRevocationTakesEffectBeforeNextToolCallAndOverridesForThisTask() = runBlocking {
        val scopes = InMemoryScopeStore()
        var revokeOnSecondCall = false
        val (tool, runs) =
            probeTool(
                name = "set_timer",
                risk = ToolRisk.SideEffect,
                capabilities = setOf(Capability.Timers),
                onExecute = {
                    if (revokeOnSecondCall) {
                        // Person flips Timers OFF in "Who can do what" mid-run!
                        scopes.setGrantState("a1", Capability.Timers, CapabilityGrantState.Denied)
                    }
                },
            )
        val provider =
            FakeModelProvider(
                listOf(
                    callTurn("c1" to "set_timer", "c2" to "set_timer", "c3" to "set_timer"),
                    ModelResponse(text = "Finished."),
                )
            )
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )
        runner.sendUserMessage("three timers")
        val paused = runner.runPending()
        val pending = assertNotNull(paused.pendingApproval)
        assertEquals(ApprovalKind.ScopeGrant, pending.kind)

        // Grant ForThisTask: c1 runs, c2 runs and triggers mid-run revocation -> c3 is immediately denied!
        revokeOnSecondCall = true
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.ForThisTask)
        // Wait: revokeOnSecondCall fires on c1! Let's verify c1 ran and c2 + c3 were IMMEDIATELY denied.
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(1, runs.get(), "Revocation during c1 must block c2 and c3 before they run")
        val results = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>()
        assertFalse(results.first { it.callId == "c1" }.isError)
        assertTrue(results.first { it.callId == "c2" }.isError)
        assertTrue(results.first { it.callId == "c2" }.output.contains("Timers"))
        assertTrue(results.first { it.callId == "c3" }.isError)
        // Next model turn no longer exposes set_timer in ModelRequest.tools.
        assertEquals(emptyList(), provider.recordedRequests[1].tools)
    }

    @Test
    fun revokingWhilePausedPreventsStaleAlwaysApprovalFromReEnabling() = runBlocking {
        val scopes = InMemoryScopeStore(mapOf("a1" to mapOf(Capability.Timers to CapabilityGrantState.Ask)))
        val (tool, runs) = probeTool("set_timer", ToolRisk.SideEffect, setOf(Capability.Timers))
        val provider = FakeModelProvider(listOf(callTurn("c1" to "set_timer"), ModelResponse(text = "Done.")))
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(tool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )
        runner.sendUserMessage("timer")
        val paused = runner.runPending()
        val pending = assertNotNull(paused.pendingApproval)

        // Person revokes Timers to Denied while the approval card is still open.
        scopes.setGrantState("a1", Capability.Timers, CapabilityGrantState.Denied)
        // Then taps stale Always on the card.
        runner.submitApproval(pending.approvalId, approved = true, grantDuration = GrantDuration.Always)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(0, runs.get())
        assertEquals(CapabilityGrantState.Denied, scopes.grantState("a1", Capability.Timers))
    }

    @Test
    fun midRunTaintOverridesPriorForThisTaskAndAlwaysGrantsForSideEffects() = runBlocking {
        val (untrustedRead, _) =
            probeTool(
                name = "read_ext",
                risk = ToolRisk.ReadOnly,
                capabilities = setOf(Capability.WorkspaceRead),
                outputProvenance = Provenance.Untrusted,
            )
        val (timerTool, timerRuns) = probeTool("set_timer", ToolRisk.SideEffect, setOf(Capability.Timers))
        val scopes =
            InMemoryScopeStore(
                mapOf(
                    "a1" to
                        mapOf(
                            Capability.WorkspaceRead to CapabilityGrantState.Allowed,
                            Capability.Timers to CapabilityGrantState.Ask,
                        )
                )
            )
        val provider =
            FakeModelProvider(
                listOf(
                    callTurn("c1" to "set_timer"),
                    callTurn("c2" to "read_ext", "c3" to "set_timer"),
                    ModelResponse(text = "Done."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "a1",
                model = "m",
                systemPrompt = "",
                provider = provider,
                tools = AgentToolRegistry(listOf(untrustedRead, timerTool)),
                eventLog = InMemoryAgentEventLog(),
                inbox = InMemoryAgentInbox(),
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { PhonePoolState.Default },
            )
        runner.sendUserMessage("start clean", id = "m1")
        // c1 pauses with ScopeGrant -> approve ForThisTask while clean.
        val p1 = runner.runPending()
        val apr1 = assertNotNull(p1.pendingApproval)
        assertEquals(ApprovalKind.ScopeGrant, apr1.kind)
        assertFalse(apr1.tainted)
        runner.submitApproval(apr1.approvalId, approved = true, grantDuration = GrantDuration.ForThisTask)

        // c1 runs; turn 2 runs read_ext (Untrusted!) -> c3 MUST pause with Action + tainted=true
        // despite ForThisTask!
        val p2 = runner.runPending()
        assertEquals(1, timerRuns.get())
        val apr2 = assertNotNull(p2.pendingApproval)
        assertEquals("c3", apr2.callId)
        assertEquals(ApprovalKind.Action, apr2.kind)
        assertTrue(apr2.tainted)
        runner.submitApproval(apr2.approvalId, approved = true, grantDuration = GrantDuration.Once)
        val done = runner.runPending()
        assertEquals(AgentRunStatus.Completed, done.status)
        assertEquals(2, timerRuns.get())
    }

    @Test
    fun forThisTaskExpiresOnRunStoppedAndRunFailed() {
        val logStopped = InMemoryAgentEventLog()
        logStopped.append(AgentEvent.RunStarted("run_1", listOf(1L), 10L))
        logStopped.append(AgentEvent.CapabilityGranted("run_1", Capability.Timers, GrantDuration.ForThisTask, 20L))
        assertEquals(setOf(Capability.Timers), AgentReplay.replay(logStopped).taskGrantedCapabilities)
        logStopped.append(AgentEvent.RunStopped("run_1", "", 30L))
        assertEquals(emptySet(), AgentReplay.replay(logStopped).taskGrantedCapabilities)

        val logFailed = InMemoryAgentEventLog()
        logFailed.append(AgentEvent.RunStarted("run_1", listOf(1L), 10L))
        logFailed.append(AgentEvent.CapabilityGranted("run_1", Capability.Timers, GrantDuration.ForThisTask, 20L))
        assertEquals(setOf(Capability.Timers), AgentReplay.replay(logFailed).taskGrantedCapabilities)
        logFailed.append(AgentEvent.RunFailed("run_1", "boom", 30L))
        assertEquals(emptySet(), AgentReplay.replay(logFailed).taskGrantedCapabilities)
    }

    // --- Property test (RAVEN-R7.md §8) -------------------------------------------------------

    /**
     * Randomized property test over `(pool, scope, grantDuration, taint, revoke-mid-run,
     * kill-resume)` sequences verifying:
     * 1. Exact §4 point 2 precedence on every tool call.
     * 2. Zero scope/task escalation when tainted or always-ask.
     * 3. `ForThisTask` never touches [ScopeStore], survives kill-resume within a run, and expires
     *    when the run ends.
     * 4. Mid-run revocation to `Denied` blocks the very next tool call.
     */
    @Test
    fun propertyTestPrecedenceAndZeroTaintedEscalation() = runBlocking {
        val rng = Random(2026_12_07)
        val cap = Capability.Location // Fake OS-gated capability so pool toggling is realistic.
        val allRisks = ToolRisk.entries
        val allStates = CapabilityGrantState.entries
        val allDurations = GrantDuration.entries

        repeat(250) { seed ->
            val initialInPool = rng.nextBoolean()
            val initialScope = allStates[rng.nextInt(allStates.size)]
            val risk = allRisks[rng.nextInt(allRisks.size)]
            val alwaysAskOverride = rng.nextBoolean()
            val isAlwaysAsk = risk == ToolRisk.Destructive || alwaysAskOverride
            // Always-ask comes either from the tool itself or from the agent's scope.
            val alwaysAskViaScope = isAlwaysAsk && rng.nextBoolean()
            val initialTainted = rng.nextBoolean()
            val killBetweenCalls = rng.nextBoolean()
            val revokeBeforeSecondCall = rng.nextBoolean()
            val grantPoolOnPrompt = rng.nextBoolean()
            val approve = rng.nextBoolean()
            val chosenDuration = allDurations[rng.nextInt(allDurations.size)]

            var inPool = initialInPool
            val scopes = InMemoryScopeStore(mapOf("agent" to mapOf(cap to initialScope)))
            val log = InMemoryAgentEventLog()
            val inbox = InMemoryAgentInbox()
            val clock = TestAgentClock()

            val runs = AtomicInteger(0)
            var midRunRevoked = false
            val tool =
                object : AgentTool<Unit> {
                    override val name = "act"
                    override val description = "Randomized probe tool"
                    override val parameters = emptySchema
                    override val risk: ToolRisk = risk
                    override val requiresApproval: Boolean = isAlwaysAsk && !alwaysAskViaScope
                    override val requiredCapabilities: Set<Capability> = setOf(cap)

                    override suspend fun execute(args: Unit, context: ToolCallContext): ToolExecutionResult {
                        val n = runs.incrementAndGet()
                        // Simulate the person flipping the switch OFF right after c1 executes.
                        if (n == 1 && revokeBeforeSecondCall && !midRunRevoked) {
                            midRunRevoked = true
                            scopes.setGrantState("agent", cap, CapabilityGrantState.Denied)
                        }
                        return ToolExecutionResult("ok", provenance = Provenance.Trusted)
                    }
                }

            val scriptedResponses =
                ArrayDeque(
                    listOf(
                        callTurn("c1" to "act"),
                        callTurn("c2" to "act"),
                        ModelResponse(text = "Done."),
                    )
                )
            var crashOnSecondTurn = killBetweenCalls
            val provider =
                object : ModelProvider {
                    override val providerId = "fake"
                    override val endpoint = "fake://prop"

                    override fun formatWirePayload(request: ModelRequest): String =
                        OpenRouterProvider.buildRequestJson(request, stream = true)

                    override suspend fun complete(
                        request: ModelRequest,
                        onStream: ((ModelStreamEvent) -> Unit)?,
                    ): ModelResponse {
                        if (crashOnSecondTurn && scriptedResponses.size == 2) {
                            crashOnSecondTurn = false
                            throw kotlinx.coroutines.CancellationException("simulated kill")
                        }
                        return scriptedResponses.removeFirstOrNull() ?: ModelResponse(text = "Done.")
                    }
                }

            fun newRunner(): AgentRunner =
                AgentRunner(
                    agentId = "agent",
                    model = "m",
                    systemPrompt = "",
                    provider = provider,
                    tools = AgentToolRegistry(listOf(tool)),
                    eventLog = log,
                    inbox = inbox,
                    clock = clock,
                    scope = AgentScope(alwaysAskTools = if (alwaysAskViaScope) setOf("act") else emptySet()),
                    scopeStore = scopes,
                    phonePool = {
                        if (inPool) PhonePoolState(PhonePoolState.NO_OS_GATE + cap)
                        else PhonePoolState.Default
                    },
                )

            val runner1 = newRunner()
            runner1.sendUserMessage(
                text = "go",
                id = "msg_seed_$seed",
                provenance = if (initialTainted) Provenance.Untrusted else Provenance.Trusted,
            )

            // Expected outcome for call 1 by §4 point 2 precedence.
            val expectedKind1: ApprovalKind? =
                when {
                    initialScope == CapabilityGrantState.Denied -> null
                    !initialInPool -> ApprovalKind.PhonePoolMissing
                    isAlwaysAsk -> ApprovalKind.AlwaysAsk
                    initialTainted && risk != ToolRisk.ReadOnly -> ApprovalKind.Action
                    initialScope == CapabilityGrantState.Ask -> ApprovalKind.ScopeGrant
                    else -> null
                }

            // Drive run 1 until completion (handling pauses and simulated kill-resume).
            var currentRunner = runner1
            var firstPauseHandled = false
            var iterations = 0
            while (iterations++ < 20) {
                val res =
                    try {
                        currentRunner.runPending()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Simulated kill -9: reconstruct fresh runner over same log/inbox/scopes.
                        currentRunner = newRunner()
                        continue
                    }

                if (res.status == AgentRunStatus.WaitingForApproval) {
                    val pending = assertNotNull(res.pendingApproval)
                    if (!firstPauseHandled) {
                        firstPauseHandled = true
                        assertEquals(
                            expectedKind1,
                            pending.kind,
                            "seed=$seed pool=$initialInPool scope=$initialScope risk=$risk alwaysAsk=$isAlwaysAsk taint=$initialTainted",
                        )
                        assertEquals(initialTainted, pending.tainted, "seed=$seed")

                        val scopeBefore = scopes.grantState("agent", cap)
                        val grantsBefore =
                            log.readFrom(0L).count { it.event is AgentEvent.CapabilityGranted }

                        if (pending.kind == ApprovalKind.PhonePoolMissing && grantPoolOnPrompt) {
                            inPool = true
                        }
                        currentRunner.submitApproval(
                            pending.approvalId,
                            approved = approve,
                            grantDuration = chosenDuration,
                        )

                        // Step once to absorb decision and execute/refuse c1.
                        val afterDecision =
                            try {
                                currentRunner.runPending()
                            } catch (_: kotlinx.coroutines.CancellationException) {
                                currentRunner = newRunner()
                                null
                            }

                        val escalationForbidden = initialTainted || isAlwaysAsk
                        // This step may also run c2, whose execution can revoke the scope to Denied.
                        val scopeAfter = scopes.grantState("agent", cap)
                        val c1Started =
                            log.readFrom(0L).any {
                                (it.event as? AgentEvent.ToolCallStarted)?.callId == "c1"
                            }
                        if (escalationForbidden && approve && chosenDuration != GrantDuration.Once) {
                            // Harness MUST refuse ForThisTask and Always on tainted or always-ask!
                            assertTrue(
                                scopeAfter == scopeBefore || scopeAfter == CapabilityGrantState.Denied,
                                "seed=$seed: tainted/alwaysAsk escalated ScopeStore to $scopeAfter!",
                            )
                            assertEquals(
                                grantsBefore,
                                log.readFrom(0L).count { it.event is AgentEvent.CapabilityGranted },
                                "seed=$seed: tainted/alwaysAsk logged CapabilityGranted!",
                            )
                            assertFalse(c1Started, "seed=$seed: tainted/alwaysAsk executed on refused $chosenDuration!")
                        }
                        if (chosenDuration == GrantDuration.ForThisTask) {
                            // ForThisTask must NEVER persist to ScopeStore.
                            assertTrue(
                                scopeAfter == scopeBefore || scopeAfter == CapabilityGrantState.Denied,
                                "seed=$seed: ForThisTask leaked into ScopeStore as $scopeAfter!",
                            )
                        }
                        if (!inPool) {
                            // Never execute while missing from phone pool!
                            assertEquals(
                                0,
                                runs.get(),
                                "seed=$seed: executed while missing from phone pool!",
                            )
                        }

                        if (afterDecision != null && afterDecision.status == AgentRunStatus.Completed) {
                            break
                        }
                        if (afterDecision != null && afterDecision.status == AgentRunStatus.WaitingForApproval) {
                            // c2 paused: verify mid-run revoke to Denied never pauses for approval!
                            val p2 = assertNotNull(afterDecision.pendingApproval)
                            if (midRunRevoked) {
                                throw AssertionError("seed=$seed: c2 paused after mid-run revoke to Denied!")
                            }
                            currentRunner.submitApproval(p2.approvalId, approved = false)
                        }
                    } else {
                        // Subsequent pause (c2): verify precedence holds on c2 too.
                        if (midRunRevoked) {
                            throw AssertionError("seed=$seed: paused for approval after Denied revocation!")
                        }
                        currentRunner.submitApproval(pending.approvalId, approved = false)
                    }
                } else {
                    assertEquals(AgentRunStatus.Completed, res.status, "seed=$seed: ${res.error}")
                    break
                }
            }

            // Invariants after run 1 ends:
            if (midRunRevoked) {
                // Mid-run revocation after c1 must have prevented c2 from ever running.
                assertEquals(1, runs.get(), "seed=$seed: c2 executed after mid-run revoke to Denied!")
            }
            if (initialScope == CapabilityGrantState.Denied) {
                assertEquals(0, runs.get(), "seed=$seed: Denied capability executed!")
                assertTrue(
                    log.readFrom(0L).none { it.event is AgentEvent.ApprovalRequested },
                    "seed=$seed: Denied capability prompted!",
                )
            }
            if (initialTainted || isAlwaysAsk) {
                // ScopeStore must never have been upgraded to Allowed from Ask during a tainted/alwaysAsk run.
                if (initialScope == CapabilityGrantState.Ask) {
                    assertFalse(
                        scopes.grantState("agent", cap) == CapabilityGrantState.Allowed,
                        "seed=$seed: tainted/alwaysAsk upgraded ScopeStore to Allowed!",
                    )
                }
            }
            // Task-scoped grants MUST have expired once the run ended.
            assertEquals(
                emptySet(),
                AgentReplay.replay(log).taskGrantedCapabilities,
                "seed=$seed: taskGrantedCapabilities did not expire when run ended!",
            )
        }
    }
}
