package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.PrivacyReceipt
import crow.agent.Provenance
import crow.agent.TestAgentClock
import crow.runtime.TestProcessHost
import crow.signals.flush
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Tests [AgentHost.readReceipts] and [AgentHost.recordReceipt] (`RAVEN-R7.md` §7):
 * - Reads model and external-provider (`fal`) receipts for one `(agentId, runId)` in order.
 * - Filters out receipts belonging to other runs or other agents.
 * - Rejects invalid agent ids and blank run ids cleanly.
 * - Remains readable even after [AgentHost.close].
 */
class AgentHostReceiptsTest {

    @Test
    fun readReceiptsReturnsRunScopedReceiptsInOrderAndIncludesRecordedExternalReceipts() =
        runBlocking {
            val root = Files.createTempDirectory("agent-host-receipts").toFile().apply { deleteOnExit() }
            val dir = AgentDirectory(root)
            val id =
                dir.create(
                        AgentProfile(
                            id = "",
                            identity = AgentIdentity(name = "Huginn", avatar = "🐦‍⬛", color = 0),
                            primary = true,
                        )
                    )
                    .id
            val process = TestProcessHost()
            val clock = TestAgentClock(initialMillis = 10_000L)
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse("First reply."),
                        ModelResponse("Second reply."),
                    )
                )
            val loggedReceipts = CopyOnWriteArrayList<PrivacyReceipt>()
            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory =
                        AgentRuntimeFactory {
                            AgentRuntimeConfig(
                                model = "test/model",
                                provider = provider,
                                tools = AgentToolRegistry(),
                            )
                        },
                    scope = process.owner.coroutineScope,
                    io = Dispatchers.IO,
                    clock = clock,
                )
            host.onRunEvent { _, event ->
                if (event is AgentHostEvent.Logged && event.event is crow.agent.AgentEvent.PrivacyReceiptRecorded) {
                    loggedReceipts += event.event.receipt
                }
            }
            fun await(predicate: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 10_000
                while (true) {
                    flush()
                    if (predicate()) return
                    check(System.currentTimeMillis() < deadline) { "timed out" }
                    Thread.sleep(5)
                }
            }

            try {
                host.enqueue(id, InboxEvent.UserMessage("u1", "Hello", Provenance.Trusted, 10_000L))
                await { loggedReceipts.size == 1 && host.observe(id).peek()?.status == crow.agent.AgentRunStatus.Completed }
                val run1Id = checkNotNull(host.observe(id).peek()?.runId)

                val falPayload = """{"prompt":"A watercolor crow"}"""
                val falReceipt =
                    PrivacyReceipt(
                        runId = run1Id,
                        provider = "fal",
                        model = "fal-ai/flux/schnell",
                        destination = "https://queue.fal.run/fal-ai/flux/schnell",
                        requestPayloadRedacted = falPayload,
                        substitutedSecrets = emptyList(),
                        timestampMillis = 10_500L,
                        turnIndex = 0,
                        payloadBytes = falPayload.toByteArray(Charsets.UTF_8).size,
                    )
                host.recordReceipt(id, falReceipt)
                await { loggedReceipts.size == 2 }

                // Run 2 should not bleed into run 1's receipts.
                host.enqueue(id, InboxEvent.UserMessage("u2", "Second", Provenance.Trusted, 11_000L))
                await { loggedReceipts.size == 3 && host.observe(id).peek()?.runId != run1Id }
                val run2Id = checkNotNull(host.observe(id).peek()?.runId)

                val run1Receipts = host.readReceipts(id, run1Id)
                assertEquals(2, run1Receipts.size)
                assertEquals("fake", run1Receipts[0].provider)
                assertEquals(1, run1Receipts[0].turnIndex)
                assertEquals("fal", run1Receipts[1].provider)
                assertEquals(0, run1Receipts[1].turnIndex)
                assertEquals(falPayload, run1Receipts[1].requestPayloadRedacted)

                val run2Receipts = host.readReceipts(id, run2Id)
                assertEquals(1, run2Receipts.size)
                assertEquals(run2Id, run2Receipts.single().runId)

                // Invalid ids and blank runId return empty cleanly.
                assertTrue(host.readReceipts("../bad", run1Id).isEmpty())
                assertTrue(host.readReceipts(id, "").isEmpty())
                assertTrue(host.readReceipts(id, "nonexistent").isEmpty())

                // Still readable after close().
                host.close()
                assertEquals(2, host.readReceipts(id, run1Id).size)
            } finally {
                host.close()
                process.close()
            }
        }
}
