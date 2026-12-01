package crow.raven

import crow.raven.backend.ChatError
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.FakeBackend
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.data.BackendMode
import crow.raven.data.ChatErrorKind
import crow.raven.data.ImageModelOption
import crow.raven.data.ImageStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreCodecs
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Images (CHAT-V1.md §5): the chat model decides when a reply is an image by calling its
 * `generate_image` tool; the reply then makes the image and keeps it.
 */
class ChatImagesTest {

    /** Hands each request to the test, which then plays fal's events by hand. */
    private class ScriptedImageBackend : ImageBackend {
        val requests = mutableListOf<ImageRequest>()
        private var onEvent: ((ImageEvent) -> Unit)? = null
        var cancels = 0

        override fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle {
            requests += request
            this.onEvent = onEvent
            return StreamHandle { cancels++ }
        }

        /** Plays [event] as fal would (from its thread), then lets the graph thread apply it. */
        fun emit(event: ImageEvent) {
            checkNotNull(onEvent) { "no request yet" }(event)
            flush()
        }

        /** Writes the image the way fal's download does, then reports it. */
        fun complete(width: Int = 1024, height: Int = 768) {
            val file = requests.last().outputFile
            file.parentFile.mkdirs()
            file.writeBytes(byteArrayOf(1, 2, 3))
            emit(ImageEvent.Completed(file, width, height))
        }
    }

    private val dir: File = Files.createTempDirectory("chat-images").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private class Setup(
        val t: TestChat,
        val images: ScriptedImageBackend,
        val chat: FakeBackend,
        val store: ReactiveStore,
    ) {
        val state
            get() = t.state

        val media
            get() = t.runner.images?.media
    }

    private fun setup(
        store: ReactiveStore = ReactiveStore(InMemoryStoreBackend()),
        mode: BackendMode = BackendMode.Fake,
        falKey: String = "",
        withImages: Boolean = true,
    ): Setup {
        val images = ScriptedImageBackend()
        val chat = FakeBackend(synchronous = true)
        val t =
            TestChat(
                chat = chat,
                store = store,
                backend = mode,
                images = if (withImages) ImageStore(MediaRepository(store), dir) else null,
                imageBackend = images,
                openRouterKey = "or-key",
                falKey = falKey,
            )
        return Setup(t, images, chat, store)
    }

    /** The model's side of an image turn: optional words, then the tool call. */
    private fun FakeBackend.draws(prompt: String, saying: String? = null) {
        scriptedResponses.addLast(
            listOfNotNull(
                saying?.let { ChatStreamEvent.TextDelta(it) },
                ChatStreamEvent.ImageRequested(prompt),
                ChatStreamEvent.Completed("tool_calls"),
            )
        )
    }

    private fun FakeBackend.says(text: String) {
        scriptedResponses.addLast(
            listOf(ChatStreamEvent.TextDelta(text), ChatStreamEvent.Completed("stop"))
        )
    }

    @Test
    fun theModelIsOfferedTheToolOnlyWhenImagesCanBeMade() {
        val s = setup()
        s.chat.says("hi")
        s.t.send("hello")
        assertTrue(s.chat.recordedRequests.single().imageTool)

        val none = setup(withImages = false)
        none.chat.says("hi")
        none.t.send("hello")
        assertFalse(none.chat.recordedRequests.single().imageTool)
    }

    @Test
    fun whenTheModelDrawsTheReplyFollowsTheQueueThenKeepsTheImage() {
        val backend = InMemoryStoreBackend()
        val s = setup(store = ReactiveStore(backend))
        s.chat.draws("a crow on a wire at dusk, film photo", saying = "Here's your crow.")
        assertTrue(s.t.send("draw me a crow"))

        val reply = s.state.messages.peek()[1]
        assertEquals("a crow on a wire at dusk, film photo", reply.imagePrompt.peek())
        assertEquals("Here's your crow.", reply.text.peek())
        assertEquals(
            MessageStatus.Streaming,
            reply.status.peek(),
            "still working: the image is being made",
        )
        assertTrue(s.state.isStreaming.peek())
        val request = s.images.requests.single()
        assertEquals("a crow on a wire at dusk, film photo", request.prompt)
        assertEquals(File(dir, "${reply.id}.png"), request.outputFile)

        s.images.emit(ImageEvent.Queued(2))
        assertEquals(2, reply.imageQueuePosition.peek())
        s.images.emit(ImageEvent.Running)
        assertNull(reply.imageQueuePosition.peek())
        s.images.complete(1024, 768)

        val image = assertNotNull(reply.image.peek())
        assertEquals(MessageStatus.Complete, reply.status.peek())
        assertFalse(s.state.isStreaming.peek())
        assertEquals(listOf(image), s.media?.items?.peek())
        assertEquals(reply.id, image.messageId)

        // After a restart (a fresh store over the same data), the reply finds its prompt and image.
        s.store.flushDisk()
        val reopened = setup(store = ReactiveStore(backend))
        reopened.state.open(reply.conversationId)
        val again = reopened.state.messages.peek()[1]
        assertEquals("a crow on a wire at dusk, film photo", again.imagePrompt.peek())
        assertEquals(image, again.image.peek())
    }

    @Test
    fun anEarlyImageReplySavedWithoutItsPromptStillShowsItsImage() {
        val backend = InMemoryStoreBackend()
        val s = setup(store = ReactiveStore(backend))
        s.chat.draws("a crow on a wire")
        s.t.send("draw me a crow")
        s.images.complete()
        val reply = s.state.messages.peek()[1]
        val image = assertNotNull(reply.image.peek())

        // What an early build stored: the reply without its prompt, the image in the media page.
        val conversation = assertNotNull(s.t.repository.conversation(reply.conversationId))
        s.t.repository.saveMessage(reply.toSnapshot().copy(imagePrompt = null), conversation)
        s.store.flushDisk()

        val reopened = setup(store = ReactiveStore(backend))
        reopened.state.open(reply.conversationId)
        val again = reopened.state.messages.peek()[1]
        assertEquals(image, again.image.peek())
        assertEquals(
            "a crow on a wire",
            again.imagePrompt.peek(),
            "the row shows the image and the replay says what was drawn",
        )
        assertNull(
            reopened.state.messages.peek()[0].image.peek(),
            "the user's message has no image",
        )
    }

    @Test
    fun theImageModelPickedInSettingsIsTheOneAsked() {
        val s = setup()
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        assertEquals(ImageModelOption.Default.id, s.images.requests.last().model)
        s.images.complete()

        s.t.settings.imageModel.value = ImageModelOption.NanoBananaPro
        s.chat.draws("a raven")
        s.t.send("draw a raven")
        assertEquals("fal-ai/nano-banana-pro", s.images.requests.last().model)
    }

    @Test
    fun theModelRemembersWhatItDrew() {
        val s = setup()
        s.chat.draws("a crow at dusk")
        s.t.send("draw a crow")
        s.images.complete()
        s.chat.says("A crow.")
        s.t.send("what did you draw?")

        val sent = s.chat.recordedRequests.last().messages
        assertEquals(
            listOf(
                MessageRole.User to "draw a crow",
                MessageRole.Assistant to "[Generated an image: a crow at dusk]",
                MessageRole.User to "what did you draw?",
            ),
            sent.map { it.role to it.text },
        )
    }

    @Test
    fun withoutAFalKeyTheReplySaysWhereToAddOne() {
        val s = setup(mode = BackendMode.OpenRouter)
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        val reply = s.state.messages.peek()[1]
        assertEquals(MessageStatus.Error, reply.status.peek())
        assertEquals(ChatErrorKind.MissingKey, reply.errorKind.peek())
        assertTrue("fal key" in reply.errorMessage.peek().orEmpty())
        assertFalse(s.state.isStreaming.peek())
        assertTrue(s.images.requests.isEmpty())

        val keyed = setup(mode = BackendMode.OpenRouter, falKey = "fal-key")
        keyed.chat.draws("a crow")
        keyed.t.send("draw a crow")
        assertEquals("fal-key", keyed.images.requests.single().apiKey)
    }

    @Test
    fun refusalsAndFailuresEndTheReplyWithoutAnImage() {
        val s = setup()
        s.chat.draws("something")
        s.t.send("draw something")
        s.images.emit(ImageEvent.Refused("declined"))
        val refused = s.state.messages.peek()[1]
        assertEquals(MessageStatus.Refused, refused.status.peek())
        assertEquals("declined", refused.errorMessage.peek())
        assertFalse(s.state.isStreaming.peek())

        s.chat.draws("something")
        s.state.retry(refused.id)
        flush()
        s.images.emit(ImageEvent.Failed(ChatError(ChatErrorKind.Network, "offline")))
        val failed = s.state.messages.peek()[1]
        assertEquals(MessageStatus.Error, failed.status.peek())
        assertNull(failed.image.peek())
        assertTrue(s.media?.items?.peek().orEmpty().isEmpty())
    }

    @Test
    fun stoppingCancelsTheJobAndIgnoresItsLateImage() {
        val s = setup()
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        val reply = s.state.messages.peek()[1]
        s.state.stop()
        flush() // the cancelled job unwinds (and cancels fal's request) on the graph thread
        assertEquals(1, s.images.cancels)
        assertEquals(MessageStatus.Stopped, reply.status.peek())
        s.images.complete()
        assertNull(reply.image.peek(), "an image arriving after Stop is dropped")
    }

    @Test
    fun deletingAThreadDeletesItsImages() {
        val s = setup()
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        s.images.complete()
        val file = File(s.state.messages.peek()[1].image.peek()?.path.orEmpty())
        assertTrue(file.exists())
        s.state.delete(s.state.messages.peek()[0].conversationId)
        assertTrue(s.media?.items?.peek().orEmpty().isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun messagesSavedBeforeImagePromptsLoadWithoutOne() {
        // Records from earlier builds: 11 fields (parent in 10), or 12 with a turn kind in 11.
        fun record(
            id: String,
            role: MessageRole,
            text: String,
            at: Long,
            parent: String?,
            kind: String?,
        ) =
            StoreCodecs.packFields(
                listOfNotNull(
                    id,
                    "conv",
                    role.name,
                    text,
                    "",
                    MessageStatus.Complete.name,
                    "",
                    "",
                    at.toString(),
                    "",
                    "p:" + parent.orEmpty(),
                    kind,
                )
            )
        val raw =
            mapOf(
                "messages/m1" to record("m1", MessageRole.User, "Q1", 10, null, null),
                "messages/m2" to record("m2", MessageRole.Assistant, "A1", 20, "m1", "Text"),
                "messages/__order__" to StoreCodecs.packFields(listOf("m1", "m2")),
                "conversations/conv" to
                    StoreCodecs.packFields(listOf("conv", "Old chat", "10", "20", "A1")),
                "conversations/__order__" to StoreCodecs.packFields(listOf("conv")),
            )
        val s = setup(store = ReactiveStore(InMemoryStoreBackend(raw)))
        s.state.open("conv")
        assertEquals(listOf(null, null), s.state.messages.peek().map { it.imagePrompt.peek() })
        assertEquals(listOf("Q1", "A1"), s.state.messages.peek().map { it.text.peek() })
    }

    @Test
    fun stoppingWhileTheImageIsMadeSavesARetryableStoppedReply() {
        val s = setup()
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        val reply = s.state.messages.peek()[1]
        assertEquals(
            MessageStatus.Streaming,
            reply.status.peek(),
            "the reply streams until its image is made",
        )
        s.state.stop()
        flush()
        assertEquals(MessageStatus.Stopped, reply.status.peek(), "never an empty Complete")
        val saved = s.t.repository.loadMessages(reply.conversationId).last()
        assertEquals(MessageStatus.Stopped, saved.status)
        assertTrue(s.state.retry(reply.id), "a stopped image reply can be retried")
    }

    @Test
    fun aFinishedImageNeverCancelsItsFalJob() {
        val s = setup()
        s.chat.draws("a crow")
        s.t.send("draw a crow")
        s.images.complete()
        assertEquals(0, s.images.cancels, "fal must not get a cancel for a job that finished")
    }
}
