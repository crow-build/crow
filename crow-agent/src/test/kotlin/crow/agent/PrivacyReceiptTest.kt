package crow.agent

import com.sun.net.httpserver.HttpServer
import crow.schema.Schemas
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * JVM verification for Raven R7f privacy receipts (`RAVEN-R7.md` §7):
 * - Byte-for-byte wire parity between `PrivacyReceipt.requestPayloadRedacted` and the HTTP body
 *   actually transmitted over the wire (captured via local `HttpServer`), including secrets added
 *   to the vault after messages/tool-call arguments containing them were already logged.
 * - Custom non-OpenRouter `ModelProvider.formatWirePayload` delegation.
 * - `AgentJsonCodec` round-trip (including multi-byte UTF-8 `payloadBytes`) and backward-compatible
 *   decoding of legacy receipts lacking `turnIndex` and `payloadBytes`.
 * - 1-based `turnIndex` counting across multi-turn runs, approval pause/resume, and subsequent runs.
 */
class PrivacyReceiptTest {
    private fun sseStop(text: String): String =
        "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"

    @Test
    fun wireParityMatchesHttpBodyByteForByteIncludingLateActivatedSecrets() = runBlocking {
        val lateSecret = "late-secret-token-987654"
        val argsSecret = "args-secret-value-456789"
        val reasoningSecret = "reasoning-secret-321098"
        val capturedBodies = CopyOnWriteArrayList<ByteArray>()
        val capturedAuth = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            capturedBodies += exchange.requestBody.readBytes()
            capturedAuth += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val resp = sseStop("All clear.").toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val clock = TestAgentClock()
            val log = InMemoryAgentEventLog()
            val inbox = InMemoryAgentInbox()
            val vault = InMemorySecretVault()

            // Pre-populate the durable log BEFORE any of the three secrets become active in vault.
            log.append(AgentEvent.RunStarted("run_1", listOf(1L), clock.nowMillis()))
            log.append(
                AgentEvent.UserMessage(
                    id = "m1",
                    text = "Earlier note containing $lateSecret and café 🐦‍⬛",
                    provenance = Provenance.Trusted,
                    timestampMillis = clock.nowMillis(),
                )
            )
            log.append(
                AgentEvent.AssistantMessage(
                    runId = "run_1",
                    text = "Checking with tool.",
                    toolCalls =
                        listOf(
                            ModelToolCall(
                                id = "call_1",
                                name = "lookup",
                                argumentsJson = """{"q":"$argsSecret"}""",
                            )
                        ),
                    reasoningDetailsJson =
                        """[{"type":"reasoning.text","text":"thinking about $reasoningSecret"}]""",
                    timestampMillis = clock.nowMillis(),
                )
            )
            log.append(
                AgentEvent.ToolResult(
                    runId = "run_1",
                    callId = "call_1",
                    toolName = "lookup",
                    output = "Tool echoed $lateSecret",
                    isError = false,
                    provenance = Provenance.Trusted,
                    timestampMillis = clock.nowMillis(),
                )
            )
            log.append(AgentEvent.RunFinished("run_1", "Done earlier.", clock.nowMillis()))

            // Secrets now become active AFTER the messages above were already persisted in the log.
            vault.put("late_key", lateSecret)
            vault.put("args_key", argsSecret)
            vault.put("reason_key", reasoningSecret)

            val apiKey = "sk-or-v1-never-in-receipt-body"
            val provider =
                OpenRouterProvider(
                    apiKeyProvider = { apiKey },
                    endpoint = "http://127.0.0.1:${server.address.port}/v1/chat/completions",
                )
            val runner =
                AgentRunner(
                    agentId = "raven-wire",
                    model = "anthropic/claude-test",
                    systemPrompt = "System prompt with $lateSecret",
                    provider = provider,
                    eventLog = log,
                    inbox = inbox,
                    vault = vault,
                    clock = clock,
                )

            runner.sendUserMessage("Follow up now")
            val result = runner.runPending()

            assertEquals(AgentRunStatus.Completed, result.status)
            assertEquals(1, capturedBodies.size)
            assertEquals(1, result.receipts.size)

            val wireBytes = capturedBodies.single()
            val wireText = wireBytes.toString(Charsets.UTF_8)
            val receipt = result.receipts.single()

            // Byte-for-byte wire parity between receipt and transmitted HTTP body.
            assertContentEquals(
                wireBytes,
                receipt.requestPayloadRedacted.toByteArray(Charsets.UTF_8),
                "PrivacyReceipt payload must match the exact HTTP body bytes sent over the wire",
            )
            assertEquals(wireBytes.size, receipt.payloadBytes)
            assertTrue(
                receipt.payloadBytes > receipt.requestPayloadRedacted.length,
                "Multi-byte UTF-8 characters must be counted in bytes, not UTF-16 code units",
            )
            assertEquals(1, receipt.turnIndex)
            assertEquals("openrouter", receipt.provider)
            assertEquals("anthropic/claude-test", receipt.model)
            assertEquals(provider.endpoint, receipt.destination)

            // None of the newly active secrets (nor the API key) may appear in the HTTP body!
            assertFalse(lateSecret in wireText, "Late user/system/tool secret leaked onto wire")
            assertFalse(argsSecret in wireText, "Late tool-call argumentsJson secret leaked onto wire")
            assertFalse(reasoningSecret in wireText, "Late reasoningDetailsJson secret leaked onto wire")
            assertFalse(apiKey in wireText, "API key leaked into body")
            assertTrue(VaultPlaceholders.REDACTED in wireText)
            // Authorization header was still sent separately on the HTTP request.
            assertEquals("Bearer $apiKey", capturedAuth.single())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customProviderUsesItsOwnFormatWirePayloadNotOpenRouterJson() = runBlocking {
        var transmittedWire = ""
        val customProvider =
            object : ModelProvider {
                override val providerId: String = "custom-xml"
                override val endpoint: String = "https://custom.example/v2/invoke"

                override fun formatWirePayload(request: ModelRequest): String =
                    buildString {
                        append("MODEL=").append(request.model).append('\n')
                        for (m in request.messages) {
                            append(m.role.wireName).append(':').append(m.content).append('\n')
                        }
                    }

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    transmittedWire = formatWirePayload(request)
                    return ModelResponse(text = "Custom reply.", finishReason = "stop")
                }
            }

        val vault = InMemorySecretVault().apply { put("pin", "secret-998877") }
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val runner =
            AgentRunner(
                agentId = "raven-custom",
                model = "custom/m1",
                systemPrompt = "Be concise.",
                provider = customProvider,
                eventLog = log,
                inbox = inbox,
                vault = vault,
                clock = TestAgentClock(),
            )
        runner.sendUserMessage("Hello secret-998877")
        val res = runner.runPending()

        assertEquals(AgentRunStatus.Completed, res.status)
        val receipt = res.receipts.single()
        assertEquals("custom-xml", receipt.provider)
        assertEquals("https://custom.example/v2/invoke", receipt.destination)
        assertEquals(transmittedWire, receipt.requestPayloadRedacted)
        assertEquals(transmittedWire.toByteArray(Charsets.UTF_8).size, receipt.payloadBytes)
        assertTrue(receipt.requestPayloadRedacted.startsWith("MODEL=custom/m1\n"))
        assertFalse("secret-998877" in receipt.requestPayloadRedacted)
        assertTrue(VaultPlaceholders.REDACTED in receipt.requestPayloadRedacted)
    }

    @Test
    fun codecRoundTripsNewFieldsAndDecodesLegacyReceiptWithoutThem() {
        val payload = """{"model":"test/m","messages":[{"role":"user","content":"سلام 🐦‍⬛"}]}"""
        val expectedBytes = payload.toByteArray(Charsets.UTF_8).size
        assertTrue(expectedBytes > payload.length)

        val receipt =
            PrivacyReceipt(
                runId = "run_7",
                provider = "openrouter",
                model = "test/m",
                destination = "https://openrouter.ai/api/v1/chat/completions",
                requestPayloadRedacted = payload,
                substitutedSecrets = listOf("api_token"),
                timestampMillis = 123_456L,
                turnIndex = 3,
                payloadBytes = expectedBytes,
            )
        val event = AgentEvent.PrivacyReceiptRecorded(receipt, receipt.timestampMillis)
        val encoded = AgentJsonCodec.encodeEvent(event)
        val decoded = AgentJsonCodec.decodeEvent(encoded) as AgentEvent.PrivacyReceiptRecorded
        assertEquals(event, decoded)
        assertEquals(3, decoded.receipt.turnIndex)
        assertEquals(expectedBytes, decoded.receipt.payloadBytes)

        // Also round-trip through FileAgentEventLog on disk.
        val dir = Files.createTempDirectory("crow-receipt-wal").toFile().apply { deleteOnExit() }
        val wal = File(dir, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { it.append(event) }
        FileAgentEventLog(wal, fsync = false).use { log ->
            val persisted = log.readFrom(0L).single().event as AgentEvent.PrivacyReceiptRecorded
            assertEquals(event, persisted)
        }

        // Legacy JSON written before R7f (missing turnIndex and payloadBytes).
        val legacyRaw =
            """{"type":"privacy_receipt","receipt":{"runId":"run_old","provider":"openrouter","model":"old/m","destination":"https://openrouter.ai/api/v1/chat/completions","requestPayloadRedacted":"{\"prompt\":\"café\"}","substitutedSecrets":[],"timestampMillis":999},"ts":999}"""
        val decodedLegacy = AgentJsonCodec.decodeEvent(legacyRaw) as AgentEvent.PrivacyReceiptRecorded
        assertEquals("run_old", decodedLegacy.receipt.runId)
        assertEquals(0, decodedLegacy.receipt.turnIndex)
        assertEquals(
            """{"prompt":"café"}""".toByteArray(Charsets.UTF_8).size,
            decodedLegacy.receipt.payloadBytes,
        )
    }

    @Test
    fun turnIndexCountsAcrossMultiTurnRunAndApprovalPauseResume() = runBlocking {
        val emptySchema = Schemas.objectOf<Unit> { construct {} }
        val readTool =
            object : AgentTool<Unit> {
                override val name = "read_item"
                override val description = "Reads an item"
                override val parameters = emptySchema
                override val risk = ToolRisk.ReadOnly

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("item=ok", provenance = Provenance.Trusted)
            }
        val deleteTool =
            object : AgentTool<Unit> {
                override val name = "delete_item"
                override val description = "Deletes an item"
                override val parameters = emptySchema
                override val risk = ToolRisk.Destructive

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("deleted", provenance = Provenance.Trusted)
            }

        val provider =
            FakeModelProvider(
                listOf(
                    // Run 1, Turn 1 -> readTool
                    ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "read_item", "{}"))),
                    // Run 1, Turn 2 -> deleteTool (pauses for approval)
                    ModelResponse("", toolCalls = listOf(ModelToolCall("c2", "delete_item", "{}"))),
                    // Run 1, Turn 3 -> final answer after approval resume
                    ModelResponse("All done."),
                    // Run 2, Turn 1 -> resets to 1
                    ModelResponse("Second run reply."),
                )
            )
        val clock = TestAgentClock()
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val registry = AgentToolRegistry(listOf(readTool, deleteTool))

        fun newRunner() =
            AgentRunner(
                agentId = "raven-turns",
                model = "test/m",
                systemPrompt = "Help.",
                provider = provider,
                tools = registry,
                eventLog = log,
                inbox = inbox,
                clock = clock,
            )

        val r1 = newRunner()
        r1.sendUserMessage("Read then delete", id = "msg_1")
        val paused = r1.runPending()
        assertEquals(AgentRunStatus.WaitingForApproval, paused.status)
        assertEquals(listOf(1, 2), paused.receipts.map { it.turnIndex })

        // Resume with a brand-new AgentRunner instance (simulating process restart after approval).
        val r2 = newRunner()
        r2.submitApproval(checkNotNull(paused.pendingApproval).approvalId, approved = true)
        val resumed = r2.runPending()
        assertEquals(AgentRunStatus.Completed, resumed.status)
        assertEquals(listOf(3), resumed.receipts.map { it.turnIndex })

        val run1Receipts =
            log.readFrom(0L)
                .mapNotNull { (it.event as? AgentEvent.PrivacyReceiptRecorded)?.receipt }
                .filter { it.runId == "run_1" }
        assertEquals(listOf(1, 2, 3), run1Receipts.map { it.turnIndex })

        // A second run starts back at turnIndex = 1.
        r2.sendUserMessage("Another question", id = "msg_2")
        val second = r2.runPending()
        assertEquals(AgentRunStatus.Completed, second.status)
        assertEquals("run_2", second.runId)
        assertEquals(listOf(1), second.receipts.map { it.turnIndex })
    }
}
