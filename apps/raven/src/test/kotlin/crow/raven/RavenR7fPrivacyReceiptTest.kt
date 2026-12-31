@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.FakeModelProvider
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PrivacyReceipt
import crow.lens.LensTheme
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.FalImageBackend
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.conversation.ConversationState
import crow.raven.data.ImageStore
import crow.raven.data.MediaRepository
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityLogScreen
import crow.raven.safety.ReceiptFormatter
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit and headless UI tests for Raven slice R7f (Privacy receipts: fal.ai receipt recording,
 * `ReceiptFormatter`, `PrivacyReceiptSheet` opened from reply footer and Activity log, `Messages`
 * vs `Raw JSON` toggle, vault handle badge, light/dark themes, and zero reactive leaks;
 * `RAVEN-R7.md` §7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR7fPrivacyReceiptTest {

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
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(5L)
        }
    }

    private fun awaitUiCondition(
        app: HeadlessApp,
        timeoutMs: Long = 10_000L,
        message: () -> String = { "UI condition not met within ${timeoutMs}ms" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            app.frames(2)
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(5L)
        }
    }

    @Test
    fun receiptFormatterParsesOpenRouterAndFalPayloadsAndDetectsVaultPlaceholders() {
        val modelBody =
            """{"model":"anthropic/claude-sonnet","messages":[{"role":"system","content":"Be helpful."},{"role":"user","content":"Fill {{vault:visa-main.number}} please"}],"stream":true}"""
        val falBody = FalImageBackend.submitBody("fal-ai/flux/schnell", "A snowy owl at dusk")
        val receipts =
            listOf(
                PrivacyReceipt(
                    runId = "run_1",
                    provider = "openrouter",
                    model = "anthropic/claude-sonnet",
                    destination = "https://openrouter.ai/api/v1/chat/completions",
                    requestPayloadRedacted = modelBody,
                    substitutedSecrets = emptyList(),
                    timestampMillis = 1_000L,
                    turnIndex = 1,
                    payloadBytes = modelBody.toByteArray(Charsets.UTF_8).size,
                ),
                PrivacyReceipt(
                    runId = "run_1",
                    provider = "fal",
                    model = "fal-ai/flux/schnell",
                    destination = "https://queue.fal.run/fal-ai/flux/schnell",
                    requestPayloadRedacted = falBody,
                    substitutedSecrets = emptyList(),
                    timestampMillis = 1_500L,
                    turnIndex = 0,
                    payloadBytes = falBody.toByteArray(Charsets.UTF_8).size,
                ),
            )

        val summary = ReceiptFormatter.summarize(receipts)
        assertEquals(listOf("openrouter", "fal"), summary.providers)
        assertEquals(listOf("openrouter.ai", "queue.fal.run"), summary.hosts)
        assertEquals(1, summary.modelTurns)
        assertEquals(1, summary.imageCalls)
        assertEquals(
            modelBody.toByteArray(Charsets.UTF_8).size + falBody.toByteArray(Charsets.UTF_8).size,
            summary.totalBytes,
        )
        assertEquals(listOf("visa-main.number"), summary.vaultPlaceholders)
        assertTrue(summary.countLine().contains("1 turn") && summary.countLine().contains("1 image"))

        val sections = ReceiptFormatter.sections(receipts)
        assertEquals(2, sections.size)
        assertEquals(listOf("Instructions", "User"), sections[0].messages.map { it.roleLabel })
        assertEquals(listOf("visa-main.number"), sections[0].messages[1].vaultPlaceholders)
        assertEquals(listOf("Image prompt"), sections[1].messages.map { it.roleLabel })
        assertEquals("A snowy owl at dusk", sections[1].messages.single().body)

        // Static system prompt documenting `{{vault:name}}` syntax must not trigger a false vault chip.
        val systemDocBody =
            """{"model":"test/m","messages":[{"role":"system","content":"Secrets appear only as {{vault:name}} placeholders."},{"role":"user","content":"Hello"}]}"""
        val docReceipt =
            PrivacyReceipt(
                runId = "run_2",
                provider = "openrouter",
                model = "test/m",
                destination = "https://openrouter.ai/api/v1/chat/completions",
                requestPayloadRedacted = systemDocBody,
                substitutedSecrets = emptyList(),
                timestampMillis = 2_000L,
                turnIndex = 1,
                payloadBytes = systemDocBody.toByteArray(Charsets.UTF_8).size,
            )
        assertTrue(ReceiptFormatter.summarize(listOf(docReceipt)).vaultPlaceholders.isEmpty())

        // Synthetic legacy provider == "tool" receipts must never inflate counts or render sections.
        val legacyToolReceipt =
            PrivacyReceipt(
                runId = "run_1",
                provider = "tool",
                model = "anthropic/claude-sonnet",
                destination = "tool:sh",
                requestPayloadRedacted = """{"cmd":"echo {{vault:secret_key}}"}""",
                substitutedSecrets = listOf("secret_key"),
                timestampMillis = 1_250L,
                turnIndex = 0,
                payloadBytes = 34,
            )
        val filteredSummary = ReceiptFormatter.summarize(receipts + legacyToolReceipt)
        assertEquals(listOf("openrouter", "fal"), filteredSummary.providers)
        assertEquals(listOf("openrouter.ai", "queue.fal.run"), filteredSummary.hosts)
        assertEquals(1, filteredSummary.modelTurns)
        assertEquals(1, filteredSummary.imageCalls)
        assertEquals(summary.totalBytes, filteredSummary.totalBytes)
        val filteredSections = ReceiptFormatter.sections(receipts + legacyToolReceipt)
        assertEquals(2, filteredSections.size)
        assertTrue(filteredSections.none { it.receipt.provider == "tool" })
    }

    @Test
    fun makeImageScrubsActiveApiKeysFromRequestReceiptReplyAndPersistedMediaItem() {
        val dataDir = tempDir("raven-r7f-scrub-media")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val primary = checkNotNull(ravens.primary())
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = true, dataDir = dataDir.absolutePath)
        val mediaRepo = MediaRepository(store)
        val images = ImageStore(mediaRepo, File(dataDir, "media"))

        val secretOpenRouterKey = "sk-or-v1-supersecret-openrouter-key-999"
        val secretFalKey = "fal-supersecret-image-key-777"
        var capturedRequest: ImageRequest? = null
        val recordingBackend =
            object : ImageBackend {
                override fun generate(
                    request: ImageRequest,
                    onEvent: (ImageEvent) -> Unit,
                ): StreamHandle {
                    capturedRequest = request
                    request.outputFile.parentFile?.mkdirs()
                    request.outputFile.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
                    onEvent(ImageEvent.Completed(request.outputFile, width = 512, height = 512))
                    return StreamHandle {}
                }
            }

        val provider =
            FakeModelProvider { _, idx ->
                when (idx) {
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "img_secret",
                                        "generate_image",
                                        """{"prompt":"Poster with $secretOpenRouterKey and $secretFalKey"}""",
                                    )
                                ),
                        )
                    else -> ModelResponse("Image done.")
                }
            }
        val chat =
            TestChat(
                store = store,
                ravens = null,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
            )
        chat.keys.openRouter.setKey(secretOpenRouterKey)
        chat.keys.fal.setKey(secretFalKey)

        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = chat.repository,
                store = store,
                settings = chat.settings,
                keys = chat.keys,
                backends = ChatBackends(chat.chat, chat.chat, recordingBackend, recordingBackend),
                images = images,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
            )
        val convState =
            ConversationState(
                repository = chat.repository,
                runner = chat.runner,
                ravenReplies = replies,
                isRavenConversation = { Ravens.ravenIdOf(it) != null },
            )

        try {
            convState.open(Ravens.conversationId(primary.id))
            convState.send("Make a poster")
            awaitCondition {
                !convState.isStreaming.peek() &&
                    convState.messages.peek().lastOrNull()?.text?.peek() == "Image done."
            }

            val req = checkNotNull(capturedRequest)
            assertFalse(secretOpenRouterKey in req.prompt)
            assertFalse(secretFalKey in req.prompt)
            assertTrue("[redacted]" in req.prompt)

            val imageBubble = convState.messages.peek().first { it.imagePrompt.peek() != null }
            val replyMsg = convState.messages.peek().last()
            val replyPrompt = checkNotNull(imageBubble.imagePrompt.peek())
            assertFalse(secretOpenRouterKey in replyPrompt)
            assertFalse(secretFalKey in replyPrompt)
            assertEquals(imageBubble.runId.peek(), replyMsg.runId.peek())

            val savedMedia = mediaRepo.items.peek().single()
            assertFalse(
                secretOpenRouterKey in savedMedia.prompt,
                "Persisted MediaItem must never store an active OpenRouter key",
            )
            assertFalse(
                secretFalKey in savedMedia.prompt,
                "Persisted MediaItem must never store an active fal key",
            )
            assertEquals(req.prompt, savedMedia.prompt)

            val runId = checkNotNull(replyMsg.runId.peek())
            val falReceipt =
                runBlocking { replies.host.readReceipts(primary.id, runId) }.single {
                    it.provider == "fal"
                }
            assertFalse(secretOpenRouterKey in falReceipt.requestPayloadRedacted)
            assertFalse(secretFalKey in falReceipt.requestPayloadRedacted)
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
    }

    @Test
    fun privacyReceiptSheetOpensFromReplyFooterAndActivityLogAndRecordsFalImageReceipt() {
        val dataDir = tempDir("raven-r7f-ui")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val primary = checkNotNull(ravens.primary())
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = true, dataDir = dataDir.absolutePath)
        val images = ImageStore(MediaRepository(store), File(dataDir, "media"))

        val provider =
            FakeModelProvider { _, idx ->
                when (idx) {
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "img_1",
                                        "generate_image",
                                        """{"prompt":"Minimalist ink raven on pine branch"}""",
                                    )
                                ),
                        )
                    else -> ModelResponse("Here is your ink raven.")
                }
            }
        val chat =
            TestChat(
                store = store,
                ravens = null,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
            )
        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = chat.repository,
                store = store,
                settings = chat.settings,
                keys = chat.keys,
                backends =
                    ChatBackends(
                        chat.chat,
                        chat.chat,
                        FakeImageBackend(synchronous = true),
                        FakeImageBackend(synchronous = true),
                    ),
                images = images,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
            )
        val convState =
            ConversationState(
                repository = chat.repository,
                runner = chat.runner,
                ravenReplies = replies,
                isRavenConversation = { Ravens.ravenIdOf(it) != null },
            )

        try {
            val convId = Ravens.conversationId(primary.id)
            convState.open(convId)
            convState.send("Draw an ink raven using {{vault:demo-handle.field}}")
            awaitCondition {
                !convState.isStreaming.peek() &&
                    convState.messages.peek().lastOrNull()?.text?.peek() == "Here is your ink raven."
            }

            val runId = checkNotNull(convState.messages.peek().last().runId.peek())
            val storedReceipts = runBlocking { replies.host.readReceipts(primary.id, runId) }
            assertEquals(3, storedReceipts.size, "Expected 2 model turns + 1 fal image receipt")
            assertEquals(1, storedReceipts[0].turnIndex)
            assertEquals("fal", storedReceipts[1].provider)
            assertEquals(0, storedReceipts[1].turnIndex)
            assertEquals(
                FalImageBackend.submitBody(
                    chat.settings.imageModel.peek().id,
                    "Minimalist ink raven on pine branch",
                ),
                storedReceipts[1].requestPayloadRedacted,
            )
            assertEquals(2, storedReceipts[2].turnIndex)

            // 1. Open PrivacyReceiptSheet from reply footer in ConversationScreen (dark + light).
            val dark = signal(true)
            val mounted = signal(true)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    if (mounted.value) {
                        LensTheme(dark = dark.value) {
                            ConversationScreen(
                                state = convState,
                                ravens = ravens,
                                settings = chat.settings,
                                keys = chat.keys,
                                connector = OpenRouterConnector(chat.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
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
                    awaitUiCondition(app) { onScreen(app, "Privacy receipt") != null }
                    app.settle()

                    tapVisible(app, "Privacy receipt")
                    awaitUiCondition(app) { onScreen(app, "API key header omitted") != null }
                    app.settle()

                    assertNotNull(onScreen(app, "2 turns · 1 image"))
                    assertNotNull(onScreen(app, "Kept as placeholder — never sent"))
                    assertNotNull(onScreen(app, "Messages"))
                    assertNotNull(onScreen(app, "Raw JSON"))
                    assertNotNull(onScreen(app, "Turn 1 · Offline demo"))

                    // Switch to Raw JSON and verify exact wire payload + Copy button.
                    tapVisible(app, "Raw JSON")
                    awaitUiCondition(app) { onScreen(app, "\"messages\":[") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Copy"))

                    // Light theme switch stays healthy.
                    dark.value = false
                    app.settle()
                    assertNotNull(onScreen(app, "Privacy receipt"))

                    // Close sheet & unmount -> zero reactive leaks.
                    tapVisible(app, "Close")
                    app.settle()
                    mounted.value = false
                    app.settle()
                    assertEquals(0, subscriberCount(dark))
                }

            // 2. Open PrivacyReceiptSheet directly from ActivityLogScreen -> Receipts filter!
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        ActivityLogScreen(
                            ravens = ravens,
                            host = replies.host,
                            ravenId = primary.id,
                            onBack = {},
                        )
                    }
                }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Receipts") != null }
                    tapVisible(app, "Receipts")
                    awaitUiCondition(app) { onScreen(app, "Sent image prompt to fal") != null }
                    app.settle()

                    // Activity row must never expose raw JSON.
                    assertNull(onScreen(app, "\"prompt\":"))

                    // Tapping the receipt row opens PrivacyReceiptSheet for that run!
                    tapVisible(app, "Sent image prompt to fal")
                    awaitUiCondition(app) { onScreen(app, "API key header omitted") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "2 turns · 1 image"))
                }
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
    }

    private fun onScreen(app: HeadlessApp, text: String): Rect? =
        visibleBounds(app) { label, _ -> label == text || text in label }

    private fun tapVisible(app: HeadlessApp, text: String) {
        val rect =
            checkNotNull(
                visibleBounds(app) { label, info ->
                    (label == text || text in label) && info.isClickable
                } ?: visibleBounds(app) { label, _ -> label == text || text in label }
            ) {
                "Could not find visible '$text' on screen"
            }
        app.tap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun visibleBounds(
        app: HeadlessApp,
        match: (label: String, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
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
            if (rect.width() > 0 && rect.height() > 0 && match(label, info)) {
                found = rect
                return
            }
            for (i in 0 until info.childCount) {
                val child = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (child != AccessibilityNodeProvider.HOST_VIEW_ID) dfs(child)
            }
        }
        dfs(AccessibilityNodeProvider.HOST_VIEW_ID)
        return found
    }
}
