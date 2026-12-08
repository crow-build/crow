package crow.agent.android

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.FileAgentInbox
import crow.agent.InboxEvent
import crow.agent.InterAgentTools
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.RavenRelay
import crow.agent.RavenRelayOutcome
import crow.agent.TaintSources
import crow.agent.TestAgentClock
import crow.runtime.TestProcessHost
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies [AgentHost.deliverToAgent] (`RAVEN-R8.md` §7): durable write to receiver's `inbox.wal`
 * before returning, automatic receiver wake-up, unknown/closed target handling, and deadlock-free
 * mutual sends between two agents.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentHostRelayTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun seedDirectory(root: File): Pair<AgentDirectory, Pair<String, String>> {
        val dir = AgentDirectory(root)
        val primary =
            dir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()),
                    primary = true,
                )
            )
        val specialist =
            dir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Shopping", "🛒", 0xFF16A34A.toInt()),
                    primary = false,
                )
            )
        return dir to (primary.id to specialist.id)
    }

    @Test
    fun deliverToAgentPersistsToReceiverInboxWalBeforeReturningAndWakesReceiver() = runBlocking {
        val root = tempDir("host-relay-durable")
        val (dir, ids) = seedDirectory(root)
        val (primaryId, shopperId) = ids
        val process = TestProcessHost(dataDir = root.absolutePath)
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val shopperDone = CountDownLatch(1)
        var shopperFinal: String? = null
        var shopperSawPrompt: String? = null

        lateinit var host: AgentHost
        val primaryProvider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        "",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "c1",
                                    "send_to_raven",
                                    """{"to_raven_id":"$shopperId","message":"Check milk supply"}""",
                                )
                            ),
                    ),
                    ModelResponse("Handed off to Shopping."),
                )
            )
        val shopperProvider =
            FakeModelProvider(listOf(ModelResponse("Added milk to your shopping list.")))

        host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory { agentId ->
                        val provider = if (agentId == primaryId) primaryProvider else shopperProvider
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools =
                                AgentToolRegistry(
                                    InterAgentTools(
                                        currentAgentId = agentId,
                                        relay = RavenRelay(host::deliverToAgent),
                                    ).all()
                                ),
                            systemPromptSource = { dir.prompt(agentId) },
                        )
                    },
                scope = hostScope,
                io = Dispatchers.IO,
                clock = TestAgentClock(5_000L),
            )
        try {
            val primaryDone = CountDownLatch(1)
            host.onRunEvent { agentId, event ->
                if (event is AgentHostEvent.RunSettled && event.result.status == AgentRunStatus.Completed) {
                    if (agentId == primaryId) primaryDone.countDown()
                    if (agentId == shopperId) {
                        shopperFinal = event.result.finalText
                        shopperDone.countDown()
                    }
                }
            }

            host.enqueue(
                agentId = primaryId,
                event =
                    InboxEvent.UserMessage(
                        id = "u1",
                        text = "Ask Shopping to check milk",
                        createdAtMillis = 5_000L,
                    ),
            )

            assertTrue(primaryDone.await(10, TimeUnit.SECONDS), "Primary run should complete")
            assertTrue(shopperDone.await(10, TimeUnit.SECONDS), "Shopper should wake and complete")
            assertEquals("Added milk to your shopping list.", shopperFinal)

            // Confirm the receiver's inbox.wal was durably created and acknowledged.
            val inboxWal = File(File(dir.home(shopperId).root, "inbox"), "inbox.wal")
            assertTrue(inboxWal.isFile && inboxWal.length() > 8L, "Receiver inbox.wal must be populated")

            shopperSawPrompt =
                shopperProvider.recordedRequests.single().messages.last().content
            assertTrue("[raven:$primaryId]" in shopperSawPrompt.orEmpty(), shopperSawPrompt)
            assertTrue("Check milk supply" in shopperSawPrompt.orEmpty(), shopperSawPrompt)
        } finally {
            host.close()
            hostScope.cancel()
            process.owner.dispose()
        }
    }

    @Test
    fun deliverToAgentHandlesUnknownTargetClosedHostAndConcurrentMutualSends() = runBlocking {
        val root = tempDir("host-relay-edges")
        val (dir, ids) = seedDirectory(root)
        val (primaryId, shopperId) = ids
        val process = TestProcessHost(dataDir = root.absolutePath)
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory = AgentRuntimeFactory { null }, // Keep events in inbox.wal without running models.
                scope = hostScope,
                io = Dispatchers.IO,
                clock = TestAgentClock(1_000L),
            )
        try {
            // Invalid and unknown targets return UnknownTarget and never create directories.
            val sampleEvent =
                InboxEvent.ExternalEvent(
                    id = "raven:r1:1:c1",
                    source = TaintSources.raven(primaryId),
                    text = "Hello",
                    provenance = Provenance.Untrusted,
                    createdAtMillis = 1_000L,
                    hopCount = 1,
                )
            assertEquals(RavenRelayOutcome.UnknownTarget, host.deliverToAgent("../bad", sampleEvent))
            assertEquals(RavenRelayOutcome.UnknownTarget, host.deliverToAgent("nonexistent", sampleEvent))
            assertFalse(File(dir.root, "agents/nonexistent").exists())

            // Concurrent mutual deliveries A -> B and B -> A persist both inbox.wal entries with no deadlock.
            val eventAB = sampleEvent.copy(id = "raven:ab", source = TaintSources.raven(primaryId))
            val eventBA = sampleEvent.copy(id = "raven:ba", source = TaintSources.raven(shopperId))
            val d1 = async(Dispatchers.IO) { host.deliverToAgent(shopperId, eventAB) }
            val d2 = async(Dispatchers.IO) { host.deliverToAgent(primaryId, eventBA) }
            assertEquals(RavenRelayOutcome.Delivered("Shopping"), d1.await())
            assertEquals(RavenRelayOutcome.Delivered("Huginn"), d2.await())

            // Both events are already durable on disk immediately after deliverToAgent returns.
            FileAgentInbox(File(dir.home(shopperId).root, "inbox"), fsync = false).use { inbox ->
                assertEquals(listOf(eventAB), inbox.pending().map { it.event })
            }
            FileAgentInbox(File(dir.home(primaryId).root, "inbox"), fsync = false).use { inbox ->
                assertEquals(listOf(eventBA), inbox.pending().map { it.event })
            }

            // Closed host returns Unavailable.
            host.close()
            assertEquals(RavenRelayOutcome.Unavailable, host.deliverToAgent(shopperId, eventAB))
        } finally {
            host.close()
            hostScope.cancel()
            process.owner.dispose()
        }
    }
}
