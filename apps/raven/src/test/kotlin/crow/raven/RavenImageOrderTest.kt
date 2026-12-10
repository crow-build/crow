@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.FakeModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.TaintSources
import crow.lens.LensTheme
import crow.raven.backend.FakeBackend
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.conversation.ConversationScreen
import crow.raven.data.BackendMode
import crow.raven.data.ImageStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplyStep
import crow.raven.data.StepState
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for chronological bubble ordering when a raven generates an image mid-reply:
 * - image then text -> two bubbles in order with the same `runId`
 * - text/thinking/steps then image then thinking/steps/text -> order preserved across bubbles
 * - image as the last thing (empty or blank final turn) -> no empty trailing bubble
 * - stop right after image vs stop mid-stream after post-image text, plus Retry preserving image
 * - persistence round-trip (`MessageCodec` + `ConversationState.open` both settled and mid-stream)
 * - taint propagation across the image split
 * - post-image approval pause without duplicating pre-image text or steps
 * - `FakeBackend` + `BackendModelProvider` `trigger:image` offline cue
 * - headless UI order check (`preText.top < Generated image.top < postText.top`) with zero leaks
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenImageOrderTest {
    private val opened = ArrayList<TestChat>()

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private class Setup(
        val chat: TestChat,
        val ravens: Ravens,
        val storeBackend: InMemoryStoreBackend,
        val mediaDir: File,
        val provider: FakeModelProvider?,
    ) {
        val id: String = checkNotNull(ravens.primary()).id
        val conversationId: String = Ravens.conversationId(id)
        val home = ravens.directory.home(id)

        fun assistants() = chat.state.messages.peek().filter { it.role == MessageRole.Assistant }

        fun settle() {
            awaitCondition {
                val asking = chat.state.messages.peek().lastOrNull()?.approval?.peek() != null
                !chat.state.isStreaming.peek() || asking
            }
        }

        fun awaitCondition(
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

        fun send(text: String): Boolean = chat.send(text).also { settle() }
    }

    private class InstantImageBackend(
        /** Set `false` in Robolectric headless UI tests to avoid native `BitmapFactory` decode. */
        private val writeFile: Boolean = true,
    ) : ImageBackend {
        override fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle {
            if (writeFile) {
                request.outputFile.parentFile?.mkdirs()
                request.outputFile.writeBytes(byteArrayOf(1, 2, 3))
            }
            onEvent(ImageEvent.Completed(request.outputFile, 1024, 768))
            return StreamHandle {}
        }
    }

    private fun setup(
        responses: List<ModelResponse> = emptyList(),
        handler: (suspend (ModelRequest, Int) -> ModelResponse)? = null,
        scripted: Boolean = true,
        imageBackend: ImageBackend = InstantImageBackend(),
        storeBackend: InMemoryStoreBackend = InMemoryStoreBackend(),
        root: File = tempDir("raven-image-order"),
        mediaDir: File = tempDir("raven-image-order-media"),
        io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    ): Setup {
        val ravens = Ravens(AgentDirectory(root))
        if (ravens.primary() == null) {
            ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        }
        val store = ReactiveStore(storeBackend)
        val provider = if (scripted) FakeModelProvider(responses, handler) else null
        val chat =
            TestChat(
                chat = FakeBackend(synchronous = true),
                store = store,
                backend = BackendMode.Fake,
                images = ImageStore(MediaRepository(store), mediaDir),
                imageBackend = imageBackend,
                openRouterKey = "or-key",
                falKey = "fal-key",
                ravens = ravens,
                provider = provider,
                io = io,
            )
        opened += chat
        val s = Setup(chat, ravens, storeBackend, mediaDir, provider)
        chat.state.open(s.conversationId)
        return s
    }

    private fun imageCall(callId: String, prompt: String, text: String = "", reasoning: String = "") =
        ModelResponse(
            text = text,
            reasoning = reasoning,
            toolCalls = listOf(ModelToolCall(callId, "generate_image", """{"prompt":"$prompt"}""")),
        )

    // --- core ordering ----------------------------------------------------------------------------

    @Test
    fun imageThenTextProducesTwoBubblesInOrderWithSameRunId() {
        val s =
            setup(
                listOf(
                    imageCall("c1", "a crow perched on cedar"),
                    ModelResponse(text = "The image you see above is a crow on cedar."),
                )
            )
        assertTrue(s.send("Draw a crow"))

        val messages = s.chat.state.messages.peek()
        assertEquals(
            listOf(MessageRole.User, MessageRole.Assistant, MessageRole.Assistant),
            messages.map { it.role },
        )
        val imageBubble = messages[1]
        val textBubble = messages[2]
        assertEquals("a crow perched on cedar", imageBubble.image.peek()?.prompt)
        assertEquals("a crow perched on cedar", imageBubble.imagePrompt.peek())
        assertEquals("", imageBubble.text.peek())
        assertEquals(MessageStatus.Complete, imageBubble.status.peek())

        assertEquals("The image you see above is a crow on cedar.", textBubble.text.peek())
        assertNull(textBubble.image.peek())
        assertNull(textBubble.imagePrompt.peek())
        assertEquals(MessageStatus.Complete, textBubble.status.peek())

        val runId = assertNotNull(imageBubble.runId.peek())
        assertEquals(runId, textBubble.runId.peek())
        assertTrue(imageBubble.createdAtMs < textBubble.createdAtMs)
    }

    @Test
    fun textThinkingAndStepsBeforeAndAfterImagePreserveOrderAcrossBubbles() {
        val s =
            setup(
                listOf(
                    ModelResponse(
                        text = "Sketching a crow first.",
                        reasoning = "Planning the crow composition.",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "w1",
                                    "write",
                                    """{"path":"memory/sketch.md","content":"crow"}""",
                                ),
                                ModelToolCall("img1", "generate_image", """{"prompt":"ink crow"}"""),
                            ),
                    ),
                    ModelResponse(
                        text = "Here is the ink crow above.",
                        reasoning = "Reviewing the generated image.",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "w2",
                                    "write",
                                    """{"path":"memory/done.md","content":"done"}""",
                                )
                            ),
                    ),
                    ModelResponse(text = "Saved a note too."),
                )
            )
        assertTrue(s.send("Draw an ink crow and note it"))

        val replies = s.assistants()
        assertEquals(2, replies.size)

        val first = replies[0]
        assertEquals("Planning the crow composition.", first.thinking.peek())
        assertNotNull(first.thinkingDurationSeconds.peek())
        assertEquals(listOf("Save memory/sketch.md"), first.steps.peek().map { it.title })
        assertEquals("Sketching a crow first.", first.text.peek())
        assertEquals("ink crow", first.image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, first.status.peek())

        val second = replies[1]
        assertEquals("Reviewing the generated image.", second.thinking.peek())
        assertNotNull(second.thinkingDurationSeconds.peek())
        assertEquals(listOf("Save memory/done.md"), second.steps.peek().map { it.title })
        assertEquals("Here is the ink crow above.\n\nSaved a note too.", second.text.peek())
        assertNull(second.image.peek())
        assertEquals(MessageStatus.Complete, second.status.peek())
        assertEquals(first.runId.peek(), second.runId.peek())
    }

    // --- no empty trailing bubble -----------------------------------------------------------------

    @Test
    fun replyEndingRightAfterImageLeavesNoEmptyTrailingBubble() {
        val s =
            setup(
                listOf(
                    imageCall("c1", "a crow at dawn", text = "Here you go."),
                    ModelResponse(text = ""),
                )
            )
        assertTrue(s.send("Draw a crow"))

        val replies = s.assistants()
        assertEquals(1, replies.size, "empty turn after image must not leave a blank bubble")
        assertEquals("Here you go.", replies[0].text.peek())
        assertEquals("a crow at dawn", replies[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, replies[0].status.peek())

        val saved = s.chat.repository.loadMessages(s.conversationId)
        assertEquals(2, saved.size)
        assertEquals(replies[0].id, saved.last().id)
    }

    @Test
    fun whitespaceOnlyTurnAfterImageLeavesNoEmptyTrailingBubble() {
        val s =
            setup(
                listOf(
                    imageCall("c1", "a crow in snow"),
                    ModelResponse(text = "  \n  "),
                )
            )
        assertTrue(s.send("Draw a crow in snow"))

        val replies = s.assistants()
        assertEquals(1, replies.size, "whitespace-only turn after image must not leave a blank bubble")
        assertEquals("a crow in snow", replies[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, replies[0].status.peek())
        assertEquals(2, s.chat.repository.loadMessages(s.conversationId).size)
    }

    // --- stop, retry, delete ----------------------------------------------------------------------

    @Test
    fun stopRightAfterImageBeforePostImageOutputKeepsImageCompleteWithoutEmptyStoppedBubble() {
        val enteredTurn2 = CompletableDeferred<Unit>()
        val releaseTurn2 = CompletableDeferred<Unit>()
        val s =
            setup(
                handler = { _, idx ->
                    if (idx == 0) {
                        imageCall("c1", "a crow in rain")
                    } else {
                        enteredTurn2.complete(Unit)
                        withContext(NonCancellable) { releaseTurn2.await() }
                        ModelResponse(text = "Late text that must not appear.")
                    }
                }
            )
        assertTrue(s.chat.send("Draw a crow"))
        s.awaitCondition {
            enteredTurn2.isCompleted &&
                s.assistants().firstOrNull()?.image?.peek() != null &&
                s.assistants().size == 2
        }

        s.chat.state.stop()
        releaseTurn2.complete(Unit)
        s.settle()

        val replies = s.assistants()
        assertEquals(1, replies.size, "empty continuation bubble must be dropped on stop")
        assertEquals("a crow in rain", replies[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, replies[0].status.peek())

        val saved = s.chat.repository.loadMessages(s.conversationId)
        assertEquals(2, saved.size)
        assertEquals(MessageStatus.Complete, saved.last().status)
    }

    @Test
    fun stopAfterPostImageTextKeepsImageCompleteMarksSecondStoppedAndRetryPreservesImage() {
        val streamedPartial = CompletableDeferred<Unit>()
        val releaseTurn2 = CompletableDeferred<Unit>()
        var turn = 0
        val provider =
            object : crow.agent.ModelProvider {
                override val providerId: String = "scripted"
                override val endpoint: String = "test://scripted"

                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    return when (turn++) {
                        0 -> {
                            val r = imageCall("c1", "a crow on pine")
                            onStream?.invoke(ModelStreamEvent.Completed(r))
                            r
                        }
                        1 -> {
                            onStream?.invoke(ModelStreamEvent.TextDelta("Starting to explain"))
                            streamedPartial.complete(Unit)
                            withContext(NonCancellable) { releaseTurn2.await() }
                            ModelResponse(text = "Starting to explain")
                        }
                        else -> {
                            val r = ModelResponse(text = "Here is the retried explanation.")
                            onStream?.invoke(ModelStreamEvent.TextDelta(r.text))
                            onStream?.invoke(ModelStreamEvent.Completed(r))
                            r
                        }
                    }
                }
            }

        val root = tempDir("raven-stop-retry")
        val mediaDir = tempDir("raven-stop-retry-media")
        val ravens = Ravens(AgentDirectory(root))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val storeBackend = InMemoryStoreBackend()
        val store = ReactiveStore(storeBackend)
        val chat =
            TestChat(
                chat = FakeBackend(synchronous = true),
                store = store,
                backend = BackendMode.Fake,
                images = ImageStore(MediaRepository(store), mediaDir),
                imageBackend = InstantImageBackend(),
                openRouterKey = "or-key",
                falKey = "fal-key",
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
            )
        opened += chat
        val s = Setup(chat, ravens, storeBackend, mediaDir, null)
        chat.state.open(Ravens.conversationId(primary.id))

        assertTrue(chat.send("Draw a crow and explain"))
        s.awaitCondition {
            streamedPartial.isCompleted &&
                s.assistants().size == 2 &&
                s.assistants()[1].text.peek() == "Starting to explain"
        }

        chat.state.stop()
        releaseTurn2.complete(Unit)
        s.settle()

        val afterStop = s.assistants()
        assertEquals(2, afterStop.size)
        assertEquals("a crow on pine", afterStop[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, afterStop[0].status.peek())
        assertEquals("Starting to explain", afterStop[1].text.peek())
        assertEquals(MessageStatus.Stopped, afterStop[1].status.peek())

        // Retry replaces only the stopped second bubble; the completed image bubble stays intact.
        assertTrue(chat.state.retry(afterStop[1].id))
        s.settle()

        val afterRetry = s.assistants()
        assertEquals(2, afterRetry.size)
        assertEquals(afterStop[0].id, afterRetry[0].id)
        assertEquals("a crow on pine", afterRetry[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, afterRetry[0].status.peek())
        assertEquals("Here is the retried explanation.", afterRetry[1].text.peek())
        assertEquals(MessageStatus.Complete, afterRetry[1].status.peek())
    }

    // --- persistence round-trip & reopen mid-stream -----------------------------------------------

    @Test
    fun persistenceRoundTripPreservesOrderImageAndRunIdAcrossReopen() {
        val root = tempDir("raven-persist")
        val mediaDir = tempDir("raven-persist-media")
        val storeBackend = InMemoryStoreBackend()
        val s =
            setup(
                listOf(
                    imageCall("c1", "a crow over lake", text = "Painting now.", reasoning = "First thought."),
                    ModelResponse(text = "See the lake above.", reasoning = "Second thought."),
                ),
                storeBackend = storeBackend,
                root = root,
                mediaDir = mediaDir,
            )
        assertTrue(s.send("Paint a crow over a lake"))

        val before = s.assistants()
        assertEquals(2, before.size)
        val runId = assertNotNull(before[0].runId.peek())

        // Direct MessageCodec round-trip on every saved row.
        val saved = s.chat.repository.loadMessages(s.conversationId)
        assertEquals(3, saved.size)
        val decoded = saved.map { MessageCodec.decode(MessageCodec.encode(it)) }
        assertEquals(saved, decoded)

        // Reopen in a fresh store & ConversationState over the same backend.
        val freshStore = ReactiveStore(storeBackend)
        val reopened =
            TestChat(
                chat = FakeBackend(synchronous = true),
                store = freshStore,
                backend = BackendMode.Fake,
                images = ImageStore(MediaRepository(freshStore), mediaDir),
                imageBackend = InstantImageBackend(),
                openRouterKey = "or-key",
                falKey = "fal-key",
                ravens = Ravens(AgentDirectory(root)),
                provider = FakeModelProvider(emptyList()),
                io = Dispatchers.IO,
            )
        opened += reopened
        reopened.state.open(s.conversationId)

        val restored = reopened.state.messages.peek().filter { it.role == MessageRole.Assistant }
        assertEquals(2, restored.size)
        assertEquals("Painting now.", restored[0].text.peek())
        assertEquals("First thought.", restored[0].thinking.peek())
        assertEquals("a crow over lake", restored[0].imagePrompt.peek())
        assertEquals("a crow over lake", restored[0].image.peek()?.prompt)
        assertEquals(runId, restored[0].runId.peek())

        assertEquals("See the lake above.", restored[1].text.peek())
        assertEquals("Second thought.", restored[1].thinking.peek())
        assertNull(restored[1].imagePrompt.peek())
        assertNull(restored[1].image.peek())
        assertEquals(runId, restored[1].runId.peek())
    }

    @Test
    fun reopeningConversationWhilePostImageBubbleStreamsKeepsBothBubblesDistinct() {
        val enteredTurn2 = CompletableDeferred<Unit>()
        val releaseTurn2 = CompletableDeferred<Unit>()
        val s =
            setup(
                handler = { _, idx ->
                    if (idx == 0) {
                        imageCall("c1", "a crow at sunset", text = "Before image.")
                    } else {
                        enteredTurn2.complete(Unit)
                        withContext(NonCancellable) { releaseTurn2.await() }
                        ModelResponse(text = "After image.")
                    }
                }
            )
        assertTrue(s.chat.send("Draw sunset"))
        s.awaitCondition { enteredTurn2.isCompleted && s.assistants().size == 2 }

        // Detach and reopen while Bubble 2 is actively streaming.
        s.chat.state.startNew()
        s.chat.state.open(s.conversationId)

        val midStream = s.assistants()
        assertEquals(2, midStream.size)
        assertTrue(midStream[0].id != midStream[1].id, "reopen must never duplicate the active bubble")
        assertEquals("Before image.", midStream[0].text.peek())
        assertEquals("a crow at sunset", midStream[0].image.peek()?.prompt)
        assertEquals(MessageStatus.Complete, midStream[0].status.peek())
        assertEquals(MessageStatus.Streaming, midStream[1].status.peek())

        releaseTurn2.complete(Unit)
        s.settle()

        val done = s.assistants()
        assertEquals(2, done.size)
        assertEquals("Before image.", done[0].text.peek())
        assertEquals("a crow at sunset", done[0].image.peek()?.prompt)
        assertEquals("After image.", done[1].text.peek())
        assertEquals(MessageStatus.Complete, done[1].status.peek())
    }

    // --- taint & post-image approval --------------------------------------------------------------

    @Test
    fun taintPropagatesFromPreImageBubbleToPostImageBubbleAndPersists() {
        val s =
            setup(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls = listOf(ModelToolCall("r1", "read", """{"path":"memory/outside.md"}""")),
                    ),
                    imageCall("img1", "a crow with a scroll", text = "Drawing what I read."),
                    ModelResponse(text = "Here is the summary below the image."),
                )
            )
        // A file written directly to disk (not recorded as trusted) is untrusted when read.
        File(s.home.workspace, "memory/outside.md").apply {
            parentFile?.mkdirs()
            writeText("Untrusted note content")
        }
        assertTrue(s.chat.send("Read outside.md and draw it"))

        // Tainted run pauses for approval on SideEffect tool generate_image; allow once.
        s.settle()
        assertNotNull(s.assistants().last().approval.peek(), "tainted generate_image must ask")
        s.chat.state.answer(approved = true)
        s.settle()

        val replies = s.assistants()
        assertEquals(2, replies.size)
        assertTrue(replies[0].tainted.peek())
        assertTrue(
            replies[0].taintSources.peek().any { it.startsWith(TaintSources.PREFIX_FILE) },
            "image bubble should carry file taint source",
        )
        assertTrue(replies[1].tainted.peek(), "post-image bubble must inherit run taint")
        assertEquals(replies[0].taintSources.peek(), replies[1].taintSources.peek())

        val saved = s.chat.repository.loadMessages(s.conversationId).filter { it.role == MessageRole.Assistant }
        assertEquals(2, saved.size)
        assertTrue(saved[0].tainted)
        assertTrue(saved[1].tainted)
        assertEquals(saved[0].taintSources, saved[1].taintSources)
    }

    @Test
    fun approvalAfterImageLandsOnContinuationBubbleWithoutDuplicatingPreImageContent() {
        val s =
            setup(
                listOf(
                    ModelResponse(
                        text = "Before image.",
                        toolCalls =
                            listOf(
                                ModelToolCall("w1", "write", """{"path":"memory/pre.md","content":"a"}"""),
                                ModelToolCall("img1", "generate_image", """{"prompt":"a crow"}"""),
                            ),
                    ),
                    ModelResponse(
                        text = "",
                        toolCalls = listOf(ModelToolCall("sh1", "sh", """{"command":"echo ok"}""")),
                    ),
                    ModelResponse(text = "Command finished."),
                )
            )
        // Primary ravens run write and generate_image without prompting, while sh always asks.
        assertTrue(s.send("Draw then run command"))
        val paused = s.assistants()
        assertEquals(2, paused.size)
        assertEquals("Before image.", paused[0].text.peek())
        assertEquals("a crow", paused[0].image.peek()?.prompt)
        assertEquals(listOf("Save memory/pre.md"), paused[0].steps.peek().map { it.title })

        assertNotNull(paused[1].approval.peek(), "approval must sit on the post-image bubble")
        assertEquals("", paused[1].text.peek(), "post-image bubble must not duplicate pre-image text")
        assertEquals(
            listOf(ReplyStep("Run echo ok", StepState.Running, "sh1")),
            paused[1].steps.peek(),
            "post-image bubble must not duplicate pre-image steps",
        )

        s.chat.state.answer(approved = true)
        s.settle()
        val finished = s.assistants()
        assertEquals(2, finished.size)
        assertEquals("Before image.", finished[0].text.peek())
        assertEquals("Command finished.", finished[1].text.peek())
        assertEquals(
            listOf(ReplyStep("Run echo ok", StepState.Done, "sh1")),
            finished[1].steps.peek(),
        )
    }

    // --- FakeBackend trigger:image cue ------------------------------------------------------------

    @Test
    fun fakeBackendTriggerImageCueProducesLeadInImageAndFollowUpInOrder() {
        val s = setup(scripted = false)
        assertTrue(s.send("trigger:image a neon crow"))

        val replies = s.assistants()
        assertEquals(2, replies.size, "trigger:image should produce an image bubble then a follow-up bubble")
        assertEquals("Let me draw a neon crow for you.", replies[0].text.peek())
        assertEquals("a neon crow", replies[0].image.peek()?.prompt)
        assertTrue(replies[0].thinking.peek().isNotEmpty())
        assertEquals(MessageStatus.Complete, replies[0].status.peek())

        assertTrue("image above" in replies[1].text.peek())
        assertTrue(replies[1].thinking.peek().isNotEmpty())
        assertNull(replies[1].image.peek())
        assertEquals(MessageStatus.Complete, replies[1].status.peek())
        assertEquals(replies[0].runId.peek(), replies[1].runId.peek())
    }

    // --- headless UI layout order verification ----------------------------------------------------

    @Test
    fun headlessConversationScreenRendersPreTextThenImageThenPostTextTopToBottom() {
        val root = tempDir("raven-image-order-ui")
        val mediaDir = tempDir("raven-image-order-ui-media")
        val process = TestProcessHost(initialForeground = true, dataDir = root.absolutePath)
        val ravens = Ravens(AgentDirectory(File(root, "ravens")))
        val primary = ravens.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
        val store = ReactiveStore(InMemoryStoreBackend())
        val provider =
            FakeModelProvider(
                listOf(
                    imageCall(
                        "c1",
                        "a crow on birch",
                        text = "First paragraph before the image.",
                        reasoning = "Pre-image thought.",
                    ),
                    ModelResponse(
                        text = "Second paragraph referring to the image above.",
                        reasoning = "Post-image thought.",
                    ),
                )
            )
        val chat =
            TestChat(
                chat = FakeBackend(synchronous = true),
                store = store,
                backend = BackendMode.Fake,
                images = ImageStore(MediaRepository(store), mediaDir),
                // Virtual path avoids native BitmapFactory decode under Robolectric while still
                // mounting ImageReply's "Generated image" TraceRow and frame.
                imageBackend = InstantImageBackend(writeFile = false),
                openRouterKey = "or-key",
                falKey = "fal-key",
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
            )
        opened += chat
        chat.state.open(Ravens.conversationId(primary.id))
        chat.send("Draw a crow")
        val deadline = System.currentTimeMillis() + 10_000L
        while (chat.state.isStreaming.peek() || chat.state.messages.peek().size < 3) {
            flush()
            check(System.currentTimeMillis() < deadline) { "reply never settled" }
            Thread.sleep(2)
        }

        val dark = signal(true)
        val mounted = signal(true)
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    if (mounted.value) {
                        LensTheme(dark = dark.value) {
                            ConversationScreen(
                                state = chat.state,
                                ravens = ravens,
                                settings = chat.settings,
                                keys = chat.keys,
                                onOpenRavens = {},
                                onOpenMedia = {},
                                onOpenSettings = {},
                                onOpenImage = {},
                            )
                        }
                    }
                }
                .use { app ->
                    app.setReducedMotion(true)
                    app.settle()

                    val preBounds =
                        assertNotNull(
                            onScreen(app, "First paragraph before the image."),
                            "pre-image text must be visible",
                        )
                    val imageBounds =
                        assertNotNull(
                            onScreen(app, "Generated image"),
                            "Generated image TraceRow must be visible",
                        )
                    val postBounds =
                        assertNotNull(
                            onScreen(app, "Second paragraph referring to the image above."),
                            "post-image text must be visible",
                        )
                    assertTrue(
                        preBounds.top < imageBounds.top,
                        "Pre-image text (${preBounds.top}) must appear above Generated image (${imageBounds.top})",
                    )
                    assertTrue(
                        imageBounds.top < postBounds.top,
                        "Generated image (${imageBounds.top}) must appear above post-image text (${postBounds.top})",
                    )

                    mounted.value = false
                    app.settle()
                    assertEquals(0, subscriberCount(dark))
                }
        } finally {
            process.close()
        }
    }

    private fun onScreen(app: HeadlessApp, text: String): Rect? {
        val provider = app.host.accessibilityNodeProvider
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        var found: Rect? = null
        fun dfs(vid: Int) {
            if (found != null) return
            val info = provider.createAccessibilityNodeInfo(vid) ?: return
            val label = listOfNotNull(info.text, info.contentDescription).joinToString(" ").trim()
            val rect = Rect()
            @Suppress("DEPRECATION") info.getBoundsInParent(rect)
            if (rect.width() > 0 && rect.height() > 0 && text in label) {
                found = rect
                return
            }
            for (i in 0 until info.childCount) {
                val childId = getChildId.invoke(info, i) as Long
                val childVid = (childId shr 32).toInt()
                dfs(childVid)
                if (found != null) return
            }
        }
        dfs(-1)
        return found
    }
}
