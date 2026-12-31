package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AgentImagesTest {
    private val folder = Files.createTempDirectory("images").toFile()
    private val home = AgentHome(File(folder, "r1"))
    private val clock = TestAgentClock()

    @AfterTest
    fun cleanUp() {
        folder.deleteRecursively()
    }

    /** A picture whose Base64 has the characters JSON or URLs might treat specially. */
    private fun picture(name: String, size: Int = 3000): AgentImage {
        val bytes = ByteArray(size) { i -> if (i % 3 == 0) -1 else (name.hashCode() + i * 7).toByte() }
        File(home.workspace, "shared/$name").apply { parentFile.mkdirs() }.writeBytes(bytes)
        return AgentImage("shared/$name", "image/jpeg")
    }

    private fun event(id: String, vararg images: AgentImage) =
        InboxEvent.ExternalEvent(
            id = id,
            source = "share:image",
            text = "A photo",
            createdAtMillis = clock.nowMillis(),
            images = images.toList(),
        )

    private fun runner(
        provider: ModelProvider,
        log: AgentEventLog = InMemoryAgentEventLog(),
        inbox: AgentInbox = InMemoryAgentInbox(),
        readImage: ((AgentImage) -> ByteArray?)? = home::readImage,
    ) =
        AgentRunner(
            agentId = "r1",
            model = "m",
            systemPrompt = "",
            provider = provider,
            eventLog = log,
            inbox = inbox,
            clock = clock,
            readImage = readImage,
        )

    @Test
    fun aPictureReachesTheModelWithItsMessageAndTaintsTheRequest() = runBlocking {
        val provider = FakeModelProvider(listOf(ModelResponse("A cat.")))
        val image = picture("cat.jpg")
        val log = InMemoryAgentEventLog()
        val runner = runner(provider, log)
        runner.inbox.enqueue(event("e1", image))
        runner.sendUserMessage("What's this?")

        assertEquals(AgentRunStatus.Completed, runner.runPending().status)

        val messages = provider.recordedRequests.single().messages
        assertEquals(1, messages.first().images.size)
        assertContentEquals(
            File(home.workspace, image.path).readBytes(),
            Base64.getDecoder().decode(messages.first().images.single().base64),
        )
        assertTrue(messages.last().images.isEmpty(), "the person's own words carry none")
        val reply = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.AssistantMessage>().single()
        assertTrue(reply.tainted)
    }

    @Test
    fun openRouterGetsTheTextThenEachPictureAsADataUrl() {
        val image = ModelImage.of("image/png", byteArrayOf(1, 2, 3, -1, -2))
        val request =
            ModelRequest(
                "m",
                listOf(
                    ModelMessage(ModelRole.User, "Look", images = listOf(image)),
                    ModelMessage(ModelRole.User, "Plain"),
                ),
            )
        val body = OpenRouterProvider.buildRequestJson(request, stream = true)
        val messages =
            (((JsonParser.parse(body) as ParseResult.Success).value as JsonValue.Obj)["messages"] as JsonValue.Arr)
                .elements
        val parts = ((messages[0] as JsonValue.Obj)["content"] as JsonValue.Arr).elements.map { it as JsonValue.Obj }
        assertEquals(listOf("text", "image_url"), parts.map { (it["type"] as JsonValue.Str).value })
        assertEquals("Look", (parts[0]["text"] as JsonValue.Str).value)
        assertEquals(
            "data:image/png;base64,${image.base64}",
            ((parts[1]["image_url"] as JsonValue.Obj)["url"] as JsonValue.Str).value,
        )
        assertEquals("Plain", ((messages[1] as JsonValue.Obj)["content"] as JsonValue.Str).value)
    }

    @Test
    fun aReceiptCountsThePictureButDoesNotKeepItsBytes() = runBlocking {
        val provider = FakeModelProvider(listOf(ModelResponse("ok")))
        val runner = runner(provider)
        runner.inbox.enqueue(event("e1", picture("cat.jpg", size = 30_000)))
        val receipt = runner.runPending().receipts.single()

        val sent = provider.formatWirePayload(provider.recordedRequests.single())
        assertEquals(sent.toByteArray().size, receipt.payloadBytes)
        assertTrue(receipt.requestPayloadRedacted.length < 1_000, "kept ${receipt.requestPayloadRedacted.length}")
        assertTrue("[30000 bytes, not repeated here]" in receipt.requestPayloadRedacted)
        assertNotNull(JsonParser.parse(receipt.requestPayloadRedacted) as? ParseResult.Success)
        Unit
    }

    @Test
    fun aModelThatTakesOnlyTextIsToldAPictureWasThere() = runBlocking {
        val provider = FakeModelProvider(listOf(ModelResponse("ok")))
        val runner = runner(provider, readImage = null)
        runner.inbox.enqueue(event("e1", picture("a.jpg"), picture("b.jpg")))
        runner.runPending()

        val message = provider.recordedRequests.single().messages.single()
        assertTrue(message.images.isEmpty())
        assertTrue("You can't see the 2 pictures here" in message.content, message.content)
    }

    @Test
    fun aDeletedPictureIsNamedInsteadOfFailingTheRun() = runBlocking {
        val provider = FakeModelProvider(listOf(ModelResponse("ok")))
        val runner = runner(provider)
        val gone = picture("gone.jpg").also { File(home.workspace, it.path).delete() }
        runner.inbox.enqueue(event("e1", gone, picture("kept.jpg")))

        assertEquals(AgentRunStatus.Completed, runner.runPending().status)
        val message = provider.recordedRequests.single().messages.single()
        assertEquals(1, message.images.size)
        assertTrue("[Picture from this message can't be shown any more.]" in message.content, message.content)
    }

    @Test
    fun onlyTheNewestPicturesGoAlong() = runBlocking {
        val provider = FakeModelProvider(listOf(ModelResponse("ok")))
        val runner = runner(provider)
        val pictures = (1..AgentImages.MAX_PER_REQUEST + 2).map { picture("$it.jpg", size = 30 + it) }
        for ((i, image) in pictures.withIndex()) runner.inbox.enqueue(event("e$i", image))
        runner.runPending()

        val messages = provider.recordedRequests.single().messages
        assertEquals(listOf(0, 0) + List(AgentImages.MAX_PER_REQUEST) { 1 }, messages.map { it.images.size })
    }

    @Test
    fun picturesSurviveTheInboxAndTheLogOnDisk() {
        val image = AgentImage("shared/a b.jpg", "image/jpeg")
        val inboxFile = File(folder, "inbox")
        FileAgentInbox(inboxFile).use { it.enqueue(event("e1", image)) }
        FileAgentInbox(inboxFile).use { inbox ->
            val event = inbox.pending().single().event as InboxEvent.ExternalEvent
            assertEquals(listOf(image), event.images)
        }
        val message =
            AgentEvent.UserMessage("m", "hi", Provenance.Untrusted, timestampMillis = 1L, images = listOf(image))
        assertEquals(message, AgentJsonCodec.decodeEvent(AgentJsonCodec.encodeEvent(message)))
    }

    @Test
    fun aPictureOutsideTheWorkspaceOrTooBigIsNotRead() {
        File(folder, "secret.jpg").writeBytes(ByteArray(10))
        home.workspace.mkdirs()
        assertNull(home.readImage(AgentImage("../../secret.jpg", "image/jpeg")))
        assertNull(home.readImage(AgentImage("../secret.jpg", "image/jpeg")))
        assertNull(home.readImage(picture("huge.jpg", size = AgentImages.MAX_BYTES.toInt() + 1)))
        assertNotNull(home.readImage(picture("fine.jpg")))
    }

    @Test
    fun aPictureKnowsItsSizeAndDoesNotPrintItsBytes() {
        for (size in 1..9) assertEquals(size, ModelImage.of("image/png", ByteArray(size)).sizeBytes)
        assertFalse("AAAA" in ModelImage.of("image/png", ByteArray(9)).toString())
    }
}
