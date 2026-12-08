package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.InboxEvent
import crow.agent.ModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelStreamEvent
import crow.agent.Provenance
import crow.agent.TaintSources
import crow.agent.TestAgentClock
import crow.runtime.TestProcessHost
import crow.signals.flush
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for atomic multi-event [AgentHost.enqueue] (`RAVEN-R8.md` §4.3):
 * - A concurrent [AgentHost.wake] between writes cannot split `[ExternalEvent, UserMessage]`
 *   across two runs (while two separate single-event `enqueue` calls with the same interleaved wake
 *   do split).
 * - Empty list is a documented no-op on open hosts and still throws on closed hosts.
 * - Mid-run safe-point draining never splits a batch: `[ExternalEvent, UserMessage]` waits
 *   together for the next run, and `[UserMessage, UserMessage]` is absorbed together under one
 *   `BatchingInbox` lock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentHostBatchEnqueueTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun createPrimary(prefix: String): Pair<AgentDirectory, AgentProfile> {
        val dir = AgentDirectory(tempDir(prefix))
        val profile =
            dir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Huginn", "🐦‍⬛", 0),
                    primary = true,
                )
            )
        return dir to profile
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

    @Test
    fun batchEnqueuePreventsConcurrentWakeFromSplittingExternalEventAndUserMessage() {
        val (dir, profile) = createPrimary("batch-atomic")
        val process = TestProcessHost()
        val provider = FakeModelProvider(listOf(ModelResponse("Summarized together.")))
        val clock = TestAgentClock(initialMillis = 1_000L)
        val settled = CopyOnWriteArrayList<AgentRunStatus>()
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(
                            model = "test/m",
                            systemPrompt = "Help.",
                            provider = provider,
                        )
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = clock,
            )
        try {
            host.onRunEvent { _, ev ->
                if (ev is AgentHostEvent.RunSettled) settled += ev.result.status
            }
            // Trigger a concurrent wake right after the first event is persisted, BEFORE the second
            // event in the batch is written, and pause briefly so a non-atomic wake would race ahead.
            host.onInboxWriteForTest = { id, written ->
                if (written is InboxEvent.ExternalEvent) {
                    host.wake(id, interactive = true)
                    Thread.sleep(40)
                }
            }

            val ext =
                InboxEvent.ExternalEvent(
                    id = "screen:tok_1",
                    source = TaintSources.screen("com.android.chrome"),
                    text = "App: Chrome\nCode [hidden:2fa-code]",
                    provenance = Provenance.Untrusted,
                    createdAtMillis = 1_000L,
                    hiddenItems = listOf(HiddenItem(HiddenItemKind.OtpCode, 1)),
                )
            val user =
                InboxEvent.UserMessage(
                    id = "u_1",
                    text = "Summarize this page",
                    provenance = Provenance.Trusted,
                    createdAtMillis = 1_001L,
                )

            host.enqueue(profile.id, listOf(ext, user), wake = true, canStartForeground = true)

            awaitCondition(message = { "Expected 1 settled run, got $settled" }) {
                settled.size == 1
            }
            // Give any stray second wake a chance to fire; there must be none.
            Thread.sleep(60)
            flush()
            assertEquals(listOf(AgentRunStatus.Completed), settled.toList())
            assertEquals(1, provider.recordedRequests.size, "Both events must enter the same single model turn")

            val userMsgs =
                provider.recordedRequests.single().messages.filter { it.role == ModelRole.User }
            assertEquals(2, userMsgs.size, "Model must see both screen ExternalEvent and UserMessage")
            assertTrue("screen:com.android.chrome" in userMsgs[0].content)
            assertEquals("Summarize this page", userMsgs[1].content)

            val receipts =
                readEvents(dir, profile.id)
                    .filterIsInstance<AgentEvent.PrivacyReceiptRecorded>()
                    .map { it.receipt }
            assertEquals(1, receipts.size)
            assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), receipts.single().hiddenItems)
        } finally {
            host.close()
            process.close()
        }

        // Control: prove that under two separate single-event calls with an interleaved wake,
        // the pair DOES split into two runs (validating the test hook above).
        val (splitDir, splitProfile) = createPrimary("batch-split-control")
        val splitProcess = TestProcessHost()
        val splitProvider =
            FakeModelProvider(
                listOf(ModelResponse("First run only saw screen."), ModelResponse("Second run saw user."))
            )
        val splitSettled = CopyOnWriteArrayList<AgentRunStatus>()
        val extWritten = CountDownLatch(1)
        val splitHost =
            AgentHost(
                process = splitProcess,
                directory = splitDir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(
                            model = "test/m",
                            systemPrompt = "Help.",
                            provider = splitProvider,
                        )
                    },
                scope = splitProcess.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = TestAgentClock(initialMillis = 2_000L),
            )
        try {
            splitHost.onRunEvent { _, ev ->
                if (ev is AgentHostEvent.RunSettled) splitSettled += ev.result.status
            }
            splitHost.onInboxWriteForTest = { _, written ->
                if (written is InboxEvent.ExternalEvent) extWritten.countDown()
            }
            splitHost.enqueue(
                splitProfile.id,
                InboxEvent.ExternalEvent(
                    id = "screen:split",
                    source = TaintSources.screen("com.android.chrome"),
                    text = "Only screen",
                    provenance = Provenance.Untrusted,
                    createdAtMillis = 2_000L,
                ),
                wake = false,
            )
            assertTrue(extWritten.await(5, TimeUnit.SECONDS))
            splitHost.wake(splitProfile.id, interactive = true)
            awaitCondition { splitSettled.size == 1 }
            splitHost.enqueue(
                splitProfile.id,
                InboxEvent.UserMessage(
                    id = "u_split",
                    text = "User question",
                    provenance = Provenance.Trusted,
                    createdAtMillis = 2_001L,
                ),
                wake = true,
            )
            awaitCondition { splitSettled.size == 2 }
            assertEquals(2, splitProvider.recordedRequests.size)
            assertEquals(
                1,
                splitProvider.recordedRequests[0].messages.count { it.role == ModelRole.User },
                "Two-call race leaves Run 1 with only the ExternalEvent",
            )
        } finally {
            splitHost.close()
            splitProcess.close()
        }
    }

    @Test
    fun emptyBatchIsNoOpWhenOpenAndThrowsWhenClosed() {
        val (dir, profile) = createPrimary("batch-empty")
        val process = TestProcessHost()
        val provider = FakeModelProvider(listOf(ModelResponse("Should never run.")))
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(model = "test/m", systemPrompt = "Help.", provider = provider)
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
            )
        try {
            host.enqueue(profile.id, emptyList(), wake = true, canStartForeground = true)
            Thread.sleep(60)
            flush()
            assertTrue(provider.recordedRequests.isEmpty(), "Empty batch must not start a run")
            assertTrue(readEvents(dir, profile.id).isEmpty(), "Empty batch must not create WAL events")
        } finally {
            host.close()
        }
        assertFailsWith<IllegalStateException> {
            host.enqueue(profile.id, emptyList(), wake = true)
        }
        process.close()
    }

    @Test
    fun midRunBatchWithExternalEventWaitsTogetherForNextRunWithoutSplitting() {
        val (dir, profile) = createPrimary("batch-midrun-ext")
        val process = TestProcessHost()
        val turn1Started = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val requests = CopyOnWriteArrayList<ModelRequest>()
        val scriptedProvider =
            object : ModelProvider {
                override val providerId: String = "fake"
                override val endpoint: String = "fake://local"
                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    requests += request
                    if (requests.size == 1) {
                        turn1Started.complete(Unit)
                        releaseTurn1.await()
                        return ModelResponse("Run 1 done.")
                    }
                    return ModelResponse("Run 2 saw screen + question.")
                }
            }
        val settled = CopyOnWriteArrayList<AgentRunStatus>()
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(model = "test/m", systemPrompt = "Help.", provider = scriptedProvider)
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
            )
        try {
            host.onRunEvent { _, ev ->
                if (ev is AgentHostEvent.RunSettled) settled += ev.result.status
            }
            host.enqueue(
                profile.id,
                InboxEvent.UserMessage("u0", "First prompt", createdAtMillis = 100L),
                wake = true,
            )
            awaitCondition { turn1Started.isCompleted }

            // Arrive mid-run: [ExternalEvent, UserMessage] must NOT split; both wait for Run 2.
            val batchWritten = CountDownLatch(2)
            host.onInboxWriteForTest = { _, _ -> batchWritten.countDown() }
            host.enqueue(
                profile.id,
                listOf(
                    InboxEvent.ExternalEvent(
                        id = "screen:mid",
                        source = TaintSources.screen("com.android.chrome"),
                        text = "Recipe text",
                        provenance = Provenance.Untrusted,
                        createdAtMillis = 200L,
                    ),
                    InboxEvent.UserMessage("u1", "Convert to grams", createdAtMillis = 201L),
                ),
                wake = true,
            )
            assertTrue(batchWritten.await(5, TimeUnit.SECONDS))
            releaseTurn1.complete(Unit)

            awaitCondition(message = { "Expected 2 runs, got $settled" }) { settled.size == 2 }
            assertEquals(2, requests.size, "Run 1 must finish cleanly; Run 2 handles the paired batch")
            val run2Users = requests[1].messages.filter { it.role == ModelRole.User }.map { it.content }
            assertTrue(run2Users.any { "Recipe text" in it })
            assertTrue(run2Users.any { it == "Convert to grams" })
        } finally {
            host.close()
            process.close()
        }
    }

    @Test
    fun midRunSteeringBatchOfUserMessagesIsAbsorbedAtomicallyAtSafePoint() {
        val (dir, profile) = createPrimary("batch-midrun-steer")
        val process = TestProcessHost()
        val turn1Started = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val firstWritten = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<ModelRequest>()
        val scriptedProvider =
            object : ModelProvider {
                override val providerId: String = "fake"
                override val endpoint: String = "fake://local"
                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    requests += request
                    if (requests.size == 1) {
                        turn1Started.complete(Unit)
                        releaseTurn1.await()
                        return ModelResponse("Turn 1 answer.")
                    }
                    return ModelResponse("Turn 2 saw both steering messages.")
                }
            }
        val settled = CopyOnWriteArrayList<AgentRunStatus>()
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(model = "test/m", systemPrompt = "Help.", provider = scriptedProvider)
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
            )
        try {
            host.onRunEvent { _, ev ->
                if (ev is AgentHostEvent.RunSettled) settled += ev.result.status
            }
            host.enqueue(
                profile.id,
                InboxEvent.UserMessage("u0", "Initial", createdAtMillis = 100L),
                wake = true,
            )
            awaitCondition { turn1Started.isCompleted }

            // Release turn 1 right between writing s1 and s2 so Run 1 hits its safe-point
            // `inbox.pending()` while the batch write is mid-flight. BatchingInbox must hold
            // `pending()` until s2 is written too, so Turn 2 sees BOTH s1 and s2 in one turn.
            host.onInboxWriteForTest = { _, written ->
                if ((written as? InboxEvent.UserMessage)?.id == "s1") {
                    firstWritten.countDown()
                    releaseTurn1.complete(Unit)
                    Thread.sleep(60)
                }
            }
            host.enqueue(
                profile.id,
                listOf(
                    InboxEvent.UserMessage("s1", "Steer part 1", createdAtMillis = 200L),
                    InboxEvent.UserMessage("s2", "Steer part 2", createdAtMillis = 201L),
                ),
                wake = true,
            )
            assertTrue(firstWritten.await(5, TimeUnit.SECONDS))

            awaitCondition(message = { "Expected settled run, got $settled" }) { settled.isNotEmpty() }
            Thread.sleep(60)
            flush()
            assertEquals(
                2,
                requests.size,
                "Safe-point drain must absorb s1 and s2 together in one follow-up turn, never split into 3 turns",
            )
            val turn2Users = requests[1].messages.filter { it.role == ModelRole.User }.map { it.content }
            assertEquals(listOf("Initial", "Steer part 1", "Steer part 2"), turn2Users)
        } finally {
            host.close()
            process.close()
        }
    }
}
