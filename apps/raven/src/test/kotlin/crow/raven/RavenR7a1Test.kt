package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.FakeModelProvider
import crow.agent.FileScopeStore
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.inject.createGraph
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.data.ImageStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageStatus
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for Raven R7a1 minimal wiring: `files/raven/scopes.json` persistence, Simple default
 * templates for existing and new ravens, unchanged primary behavior, live revocation, and scope
 * cleanup on raven deletion (`RAVEN-R7.md` §§1–2).
 */
class RavenR7a1Test {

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
            if (System.currentTimeMillis() >= deadline) throw AssertionError(message())
            Thread.sleep(10L)
        }
    }

    @Test
    fun graphPersistsScopesAtFilesRavenScopesJsonAndSeedsExistingAndNewRavens() {
        val dataDir = tempDir("raven-r7a1-data")
        val ravensDir = File(File(dataDir, "raven"), "ravens")
        // Pre-populate an existing R5/R6 primary raven before creating the graph (no scopes.json yet).
        val preDir = AgentDirectory(ravensDir)
        val existingPrimary =
            preDir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                    primary = true,
                )
            )
        val expectedScopesFile = File(File(dataDir, "raven"), "scopes.json")
        assertFalse(expectedScopesFile.exists())

        val process = TestProcessHost(dataDir = dataDir.absolutePath)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(ReactiveStore(InMemoryStoreBackend()))
            }
        try {
            // Touch ravenReplies to start seeding existing ravens on IO.
            val replies = graph.ravenReplies
            val fileStore = assertNotNull(graph.scopes as? FileScopeStore)
            assertEquals(expectedScopesFile.canonicalPath, fileStore.file.canonicalPath)

            awaitCondition { expectedScopesFile.isFile && graph.scopes.agentScopes(existingPrimary.id).isNotEmpty() }
            assertEquals(RavenScopes.PRIMARY_SIMPLE, graph.scopes.agentScopes(existingPrimary.id))

            // Creating a new specialist seeds its Simple specialist template into scopes.json.
            val specialist =
                graph.ravens.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]),
                    )
                )
            awaitCondition { graph.scopes.agentScopes(specialist.id).isNotEmpty() }
            assertEquals(RavenScopes.SPECIALIST_SIMPLE, graph.scopes.agentScopes(specialist.id))

            // Reloading from disk matches verbatim.
            val reloaded = FileScopeStore(expectedScopesFile)
            assertEquals(RavenScopes.PRIMARY_SIMPLE, reloaded.agentScopes(existingPrimary.id))
            assertEquals(RavenScopes.SPECIALIST_SIMPLE, reloaded.agentScopes(specialist.id))

            // Closing RavenReplies leaves zero leaked subscribers on ravens.list.
            @OptIn(SignalInspection::class)
            run {
                replies.close()
                assertEquals(0, subscriberCount(graph.ravens.list))
            }
        } finally {
            graph.close()
            process.close()
        }
    }

    @Test
    fun primaryKeepsExistingBehaviorWithoutSurprisePromptsAndHonorsLiveRevocation() {
        val dir = tempDir("raven-r7a1-behavior")
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(
                AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                "Ada",
            )
        val store = ReactiveStore(InMemoryStoreBackend())
        val images = ImageStore(MediaRepository(store), File(dir, "media"))
        val provider =
            FakeModelProvider(
                listOf(
                    // Primary writes memory, sets a timer, and generates an image: all Allowed in Simple primary!
                    ModelResponse(
                        text = "",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "c1",
                                    "write",
                                    """{"path":"memory/note.md","content":"tea"}""",
                                ),
                                ModelToolCall(
                                    "c2",
                                    "set_timer",
                                    """{"label":"Tea","prompt":"Steep tea","in_minutes":5}""",
                                ),
                                ModelToolCall(
                                    "c3",
                                    "generate_image",
                                    """{"prompt":"A cup of green tea"}""",
                                ),
                            ),
                    ),
                    ModelResponse(text = "All set."),
                    // Second message: after denying ImageGeneration, generate_image is omitted from tools.
                    ModelResponse(text = "No image tool."),
                )
            )
        val stubImageBackend =
            object : ImageBackend {
                override fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle {
                    request.outputFile.parentFile?.mkdirs()
                    request.outputFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                    onEvent(ImageEvent.Completed(request.outputFile, 64, 64))
                    return StreamHandle {}
                }
            }
        val chat =
            TestChat(
                store = store,
                images = images,
                imageBackend = stubImageBackend,
                ravens = ravens,
                provider = provider,
            )
        try {
            val convId = Ravens.conversationId(primary.id)
            chat.state.open(convId)
            chat.send("Save note, set timer, make image")
            awaitCondition {
                !chat.state.isStreaming.peek() &&
                    chat.state.messages.peek().lastOrNull()?.text?.peek() == "All set."
            }
            val assistantBubbles =
                chat.state.messages.peek().filter { it.role == crow.raven.data.MessageRole.Assistant }
            assertEquals(2, assistantBubbles.size)
            val imageReply = assistantBubbles[0]
            val textReply = assistantBubbles[1]
            assertNotNull(imageReply.image.peek())
            assertNull(imageReply.approval.peek())
            assertEquals("All set.", textReply.text.peek())
            assertNull(textReply.approval.peek())
            assertEquals(imageReply.runId.peek(), textReply.runId.peek())
            assertTrue(File(ravens.directory.home(primary.id).workspace, "memory/note.md").isFile)

            // Revoke ImageGeneration -> omitted from the next turn's tool definitions.
            val replies = checkNotNull(chat.ravenReplies)
            replies.scopeStore.setGrantState(primary.id, Capability.ImageGeneration, CapabilityGrantState.Denied)
            chat.send("Another?")
            awaitCondition {
                chat.state.messages.peek().lastOrNull()?.text?.peek() == "No image tool."
            }
            val lastToolNames = provider.recordedRequests.last().tools.map { it.name }
            assertFalse("generate_image" in lastToolNames)
            assertTrue("read" in lastToolNames)
        } finally {
            chat.close()
        }
    }

    @Test
    fun deleteRavenRevokesPersistedScopesSoReusedSlugStartsFresh() {
        val dataDir = tempDir("raven-r7a1-delete")
        val process = TestProcessHost(dataDir = dataDir.absolutePath)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(ReactiveStore(InMemoryStoreBackend()))
            }
        try {
            graph.ravenReplies
            graph.ravens.createPrimary(
                AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                "",
            )
            val specialist =
                graph.ravens.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]),
                    )
                )
            awaitCondition { graph.scopes.agentScopes(specialist.id).isNotEmpty() }
            // Customize scope: grant Vault = Allowed and revoke Timers = Denied.
            graph.scopes.setGrantState(specialist.id, Capability.Vault, CapabilityGrantState.Allowed)
            graph.scopes.setGrantState(specialist.id, Capability.Timers, CapabilityGrantState.Denied)

            deleteRaven(graph, specialist.id)
            awaitCondition {
                !graph.ravens.directory.home(specialist.id).exists() &&
                    graph.scopes.agentScopes(specialist.id).isEmpty()
            }
            assertEquals(CapabilityGrantState.Ask, graph.scopes.grantState(specialist.id, Capability.Vault))

            // Creating a new raven with the same name reuses the slug and gets fresh Simple defaults.
            val recreated =
                graph.ravens.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]),
                    )
                )
            assertEquals(specialist.id, recreated.id)
            awaitCondition { graph.scopes.agentScopes(recreated.id).isNotEmpty() }
            assertEquals(RavenScopes.SPECIALIST_SIMPLE, graph.scopes.agentScopes(recreated.id))
        } finally {
            graph.close()
            process.close()
        }
    }
}
