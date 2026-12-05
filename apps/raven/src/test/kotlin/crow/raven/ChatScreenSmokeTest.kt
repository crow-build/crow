@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatError
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.backend.StreamHandle
import crow.raven.data.BackendMode
import crow.raven.data.ChatAccent
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.GlassLook
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.ThemeMode
import crow.raven.models.ModelCatalog
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.test.HeadlessApp
import crow.ui.test.TestProcessHost
import crow.ui.test.headless
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless smoke test of Raven's Conversations, Conversation, and Settings screens powered by
 * [FakeBackend].
 */
@RunWith(RobolectricTestRunner::class)
class ChatScreenSmokeTest {

    @Test
    fun anyOpenRouterModelCanBePickedFromSettings() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost()
        val source = FakeSource()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ModelCatalog>(ModelCatalog(store, source, process.owner.coroutineScope))
                replace<ImageStore>(
                    ImageStore(
                        MediaRepository(store),
                        Files.createTempDirectory("chat-models").toFile(),
                    )
                )
            }
        headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                RavenRoot(graph, initialRoute = ChatRoute.Settings)
            }
            .use { app ->
                app.settle()
                fun onScreen(text: String): Rect? =
                    visibleBounds(app) { label, _ -> label != null && text in label }
                fun tapVisible(text: String) {
                    val r = checkNotNull(onScreen(text)) { "\"$text\" isn't on the visible page" }
                    app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)
                }

                assertEquals(0, source.calls, "Settings alone doesn't fetch the list")
                tapVisible("openai/gpt-6-luna")
                app.settle()
                assertEquals(1, source.calls, "the picker fetches a missing list")
                assertNotNull(onScreen("Claude Opus 5.5"))
                assertNull(onScreen("No Tools"), "models without tools aren't offered")

                tap(
                    app,
                    checkNotNull(visibleBounds(app) { _, info -> info.isEditable }) {
                        "no search field"
                    },
                )
                app.settle()
                app.type("opus")
                app.settle()
                assertNull(onScreen("GPT-6 Luna"), "search narrows the list")
                tapVisible("Claude Opus 5.5")
                app.settle()

                assertEquals("anthropic/claude-opus-5.5", graph.settings.modelId.peek())
                assertNotNull(onScreen("OPENROUTER API KEY"), "picking goes back to Settings")
                assertNotNull(onScreen("anthropic/claude-opus-5.5"), "which shows the new model")
            }
    }

    private fun tap(app: HeadlessApp, r: Rect) =
        app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)

    @Test
    fun shellPagesSendCopyAndSettings() {
        // The real graph, with an in-memory store, fake backends and in-memory keys.
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val mediaDir = Files.createTempDirectory("chat-smoke").toFile()
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
            }
        val state = graph.conversation
        val settings = graph.settings

        headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                RavenRoot(graph)
            }
            .use { app ->
                app.settle()
                // The pager keeps its neighbours mounted, so the node tree has all three pages; the
                // accessibility tree has only the visible one. Look and tap through it, as a user
                // would.
                fun onScreen(text: String): Rect? =
                    visibleBounds(app) { label, _ -> label != null && text in label }
                fun tap(r: Rect) =
                    app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)
                fun tapVisible(text: String) =
                    tap(checkNotNull(onScreen(text)) { "\"$text\" isn't on the visible page" })
                fun tapComposer() =
                    tap(
                        checkNotNull(visibleBounds(app) { _, info -> info.isEditable }) {
                            "no visible composer"
                        }
                    )

                // Cold start: the middle page, an empty new chat.
                assertNotNull(onScreen("What can I help with?"), "the app opens on the chat page")
                assertNull(onScreen("No threads yet"), "the threads page is off screen")
                // A fresh chat shows no title and no new-chat button: only threads and media.
                assertNull(onScreen("New chat"))
                assertNotNull(onScreen("Media"))

                // Send through the composer.
                tapComposer()
                app.settle()
                app.type("Hello Crow")
                app.settle()
                tapVisible("Send")
                app.settle()
                assertNotNull(onScreen("Hello Crow"), "Sent user message must appear")
                assertNotNull(
                    onScreen("Hello from Raven"),
                    "Streamed FakeBackend reply must appear",
                )
                assertNotNull(onScreen("Thought for"), "Collapsed reasoning trace row must appear")
                // Tapping the collapsed reasoning row expands it to show reasoning text.
                val reasoningSnippet =
                    state.messages.peek().last().thinking.peek().lineSequence().first()
                assertNull(onScreen(reasoningSnippet), "Completed reasoning starts auto-collapsed")
                tapVisible("Thought for")
                app.settle()
                assertNotNull(
                    onScreen(reasoningSnippet),
                    "Tapping reasoning row expands its reasoning text",
                )
                tapVisible("Thought for")
                app.settle()
                assertNull(onScreen(reasoningSnippet), "Tapping reasoning row again collapses it")
                assertNotNull(onScreen("New chat"), "a chat with messages offers a new one")
                assertNotNull(
                    visibleBounds(app) { label, info ->
                        info.isClickable &&
                            label != null &&
                            "Threads" in label &&
                            "Hello Crow" in label
                    },
                    "threads and the chat's title share one pill",
                )

                // Copy on the reply turns into a check.
                tapVisible("Copy")
                app.settle()
                assertNotNull(onScreen("Copied"))

                // Tapping the user bubble reveals its own Copy action; tapping again hides it.
                tapVisible("Hello Crow")
                app.settle()
                assertNotNull(
                    onScreen("Copy"),
                    "tapping user bubble reveals its Copy action",
                )
                tapVisible("Hello Crow")
                app.settle()
                assertNull(onScreen("Copy"), "tapping user bubble again hides its Copy action")

                // Threads page: the saved chat is listed; back returns to the chat.
                tapVisible("Threads")
                app.settle()
                assertNotNull(
                    onScreen("New thread"),
                    "threads page (with its new-thread button) is on screen",
                )
                assertNull(onScreen("Thought for"), "the chat page is off screen")
                assertTrue(app.back(), "back from the threads page is handled")
                app.settle()
                assertNotNull(onScreen("Hello from Raven"), "back returns to the chat page")

                // Media page to the right, and back.
                app.fling(380f, 500f, 40f, 500f)
                app.settle()
                assertNotNull(onScreen("No images yet"))
                assertTrue(app.back())
                app.settle()
                assertNotNull(onScreen("Hello from Raven"))

                // A rightward swipe on the chat belongs to the pager (threads), not to the route
                // gesture.
                app.drag(40f, 500f, 380f, 500f)
                app.settle()
                assertNotNull(
                    onScreen("New thread"),
                    "swiping right on the chat shows the threads page",
                )

                // Settings sits over the pager: open it from the threads page, toggle Light, come
                // back.
                tapVisible("Settings")
                app.settle()
                assertNotNull(onScreen("OPENROUTER API KEY"))
                assertNotNull(onScreen("GPT-6 Luna"))
                assertNotNull(onScreen("FAL API KEY"))
                // The appearance controls are further down Settings: scroll until they're well
                // inside the screen.
                fun scrollTo(text: String, maxBottom: Float = 760f) {
                    repeat(6) {
                        val r = onScreen(text)
                        if (
                            r != null &&
                                r.top / app.density > 140f &&
                                r.bottom / app.density < maxBottom
                        )
                            return
                        app.drag(200f, 700f, 200f, 300f)
                        app.settle()
                    }
                    error("couldn't scroll \"$text\" into view")
                }
                scrollTo("Teal theme color")
                tapVisible("Light")
                app.settle()
                assertEquals(ThemeMode.Light, settings.theme.peek())
                tapVisible("Teal theme color")
                app.settle()
                assertEquals(ChatAccent.Teal, settings.accent.peek())
                tapVisible("Frosted")
                app.settle()
                assertEquals(GlassLook.Frosted, settings.glass.peek())
                // Drag it away from mid-screen, iOS-style (the edge belongs to the system on
                // Android 13).
                // Start on plain text: a segmented control under the finger keeps a horizontal
                // drag.
                // The last thing on the page: at the end of the scroll it sits low, above the nav
                // bar.
                scrollTo("FakeBackend streams canned replies", maxBottom = 870f)
                val plain =
                    checkNotNull(onScreen("FakeBackend streams canned replies")) {
                        "Debug footer not on screen"
                    }
                val y = plain.exactCenterY() / app.density
                app.fling(120f, y, 400f, y)
                app.settle()
                assertNull(
                    onScreen("OPENROUTER API KEY"),
                    "a drag from mid-screen dismisses Settings",
                )
                assertNotNull(
                    onScreen("Hello Crow"),
                    "back from Settings shows the threads page again",
                )
            }

        assertEquals(0, subscriberCount(state.messages), "No leaked messages subscribers")
        assertEquals(0, subscriberCount(state.isStreaming), "No leaked isStreaming subscribers")
        assertEquals(0, subscriberCount(settings.theme), "No leaked theme subscribers")
        graph.close()
        process.close()
        mediaDir.deleteRecursively()
    }

    @Test
    fun imageTurnUsesTraceRowAndFailedPreflightKeepsUserMessageUnseen() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        // Avoid background-thread BitmapFactory decoding under Robolectric Native Graphics by
        // completing with a virtual file path; this still mounts ImageReply's TraceRow and frame.
        val stubImages =
            object : ImageBackend {
                override fun generate(
                    request: ImageRequest,
                    onEvent: (ImageEvent) -> Unit,
                ): StreamHandle {
                    onEvent(ImageEvent.Completed(request.outputFile, 512, 512))
                    return StreamHandle {}
                }
            }
        val mediaDir = Files.createTempDirectory("raven-r3-smoke").toFile()
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, stubImages, stubImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
            }

        try {
            // 1. Image reply renders "Generated image" TraceRow and expands its prompt on tap.
            fake.scriptedResponses.addLast(
                listOf(
                    ChatStreamEvent.ImageRequested("a raven perched on cedar"),
                    ChatStreamEvent.Completed("tool_calls"),
                )
            )
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    fun tapVisible(text: String) {
                        val r = checkNotNull(onScreen(text)) { "\"$text\" isn't on screen" }
                        tap(app, r)
                    }

                    graph.conversation.send("Draw a raven")
                    app.settle()
                    assertNotNull(onScreen("Generated image"), "ImageReply must render TraceRow")
                    fun promptTextOnScreen(): Rect? =
                        visibleBounds(app) { _, info ->
                            info.text?.toString()?.contains("a raven perched on cedar") == true
                        }
                    assertNull(
                        promptTextOnScreen(),
                        "image prompt text stays collapsed until TraceRow is tapped",
                    )
                    tapVisible("Generated image")
                    app.settle()
                    assertNotNull(
                        promptTextOnScreen(),
                        "tapping Generated image TraceRow reveals the prompt text",
                    )

                    // 2. Network failure keeps the user message Sent (not Seen).
                    fake.scriptedResponses.addLast(
                        listOf(
                            ChatStreamEvent.Failed(
                                ChatError(ChatErrorKind.Network, "No internet connection")
                            )
                        )
                    )
                    graph.conversation.send("Are you online?")
                    app.settle()
                    val failedUserMsg = graph.conversation.messages.peek().dropLast(1).last()
                    assertEquals(
                        false,
                        graph.conversation.isUserMessageSeen(failedUserMsg.id),
                        "Network-failed turn must not mark the user message Seen",
                    )
                    // Error turn shows exactly one Retry button (inside InlineMessageNotice, not duplicated in footer).
                    val retryCount = countVisible(app) { label, info ->
                        info.isClickable && label != null && "Retry" in label
                    }
                    assertEquals(1, retryCount, "Error turn must not duplicate Retry button")
                }
        } finally {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
    }

    private fun countVisible(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Int {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        var count = 0
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                count++
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(childId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return count
    }

    /**
     * Bounds in px of the first accessibility node (tree order) that [matches] its label and info.
     */
    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            // A button announces its description over its text, so match either.
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID)
                    search(childId)?.let {
                        return it
                    }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
