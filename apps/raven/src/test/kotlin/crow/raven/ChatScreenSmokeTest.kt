@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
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
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ConversationRepository
import crow.raven.data.Conversation
import crow.raven.data.ChatMessage
import crow.raven.data.GlassLook
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.ThemeMode
import crow.raven.settings.SettingsPage
import crow.raven.models.ModelCatalog
import crow.raven.ravens.Ravens
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.test.HeadlessApp
import crow.ui.test.TestProcessHost
import crow.ui.test.headless
import java.io.File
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
                replace<Ravens>(ravens())
                replace<ModelCatalog>(ModelCatalog(store, source, process.owner.coroutineScope))
                replace<ImageStore>(
                    ImageStore(
                        MediaRepository(store),
                        Files.createTempDirectory("chat-models").toFile(),
                    )
                )
            }
        headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                RavenRoot(graph, initialRoute = ChatRoute.SettingsSection(SettingsPage.Replies))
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
                assertNotNull(onScreen("Thinking"), "picking goes back to Settings")
                assertNotNull(onScreen("anthropic/claude-opus-5.5"), "which shows the new model")
            }
    }

    @Test
    fun aRavenGetsItsOwnModelFromTheEditorAndCanFollowSettingsAgain() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost()
        val ravens = ravens()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                replace<ModelCatalog>(ModelCatalog(store, FakeSource(), process.owner.coroutineScope))
                replace<ImageStore>(
                    ImageStore(MediaRepository(store), Files.createTempDirectory("raven-model").toFile())
                )
            }
        headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                RavenRoot(graph, initialRoute = ChatRoute.EditRaven("huginn"))
            }
            .use { app ->
                app.settle()
                fun onScreen(text: String): Rect? =
                    visibleBounds(app) { label, _ -> label != null && text in label }
                fun tapVisible(text: String) =
                    tap(app, checkNotNull(onScreen(text)) { "\"$text\" isn't on the visible page" })
                fun scrollTo(text: String) {
                    repeat(8) {
                        val r = onScreen(text)
                        if (r != null && r.bottom / app.density <= 780f) return
                        app.drag(200f, 700f, 200f, 300f)
                        app.settle()
                    }
                    error("couldn't scroll \"$text\" into view")
                }
                fun awaitSaved(saved: () -> Boolean) {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (!saved()) {
                        check(System.currentTimeMillis() < deadline) { "the edit wasn't saved" }
                        app.settle()
                        Thread.sleep(10)
                    }
                }

                scrollTo("Same as Settings")
                tapVisible("Same as Settings")
                app.settle()
                assertNotNull(onScreen("Claude Opus 5.5"), "the picker lists the models")
                tapVisible("Claude Opus 5.5")
                app.settle()
                assertNotNull(onScreen("anthropic/claude-opus-5.5"), "the editor shows the pick")
                awaitSaved { ravens.byId("huginn")?.model == "anthropic/claude-opus-5.5" }

                scrollTo("anthropic/claude-opus-5.5")
                tapVisible("anthropic/claude-opus-5.5")
                app.settle()
                tapVisible("Same as Settings")
                app.settle()
                awaitSaved { ravens.byId("huginn")?.model == null }

                // Leaving at once keeps what was just written, without waiting for the next save.
                assertNotNull(onScreen("Name"))
                tap(app, checkNotNull(visibleBounds(app) { _, info -> info.isEditable }))
                app.settle()
                app.type("!")
                app.close()
                assertEquals(true, ravens.byId("huginn")?.identity?.name?.contains("!"))
                assertEquals(BackendMode.Fake, graph.settings.backend.peek())
            }
    }

    @Test
    fun aSearchResultOpensTheChatOnItsWords() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val process = TestProcessHost()
        val ravens = ravens()
        val chat = Ravens.conversationId("huginn")
        ConversationRepository(store).let { repository ->
            fun save(id: String, at: Long, role: MessageRole, text: String) =
                repository.saveMessage(
                    ChatMessage(id, chat, role, text, createdAtMs = at),
                    Conversation(chat, "Huginn", 1, at, text.take(40)),
                )
            val steps = (1..60).joinToString("\n\n") { if (it == 30) "Take the ferry to Naxos." else "Step $it." }
            save("m1", 1, MessageRole.User, "Plan the islands")
            save("m2", 2, MessageRole.Assistant, steps)
            for (i in 3..60) save("m$i", i.toLong(), MessageRole.User, "And then? $i")
        }
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(
                    ImageStore(MediaRepository(store), Files.createTempDirectory("raven-search").toFile())
                )
                replace<Ravens>(ravens)
            }
        headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) { RavenRoot(graph) }
            .use { app ->
                app.settle()
                fun onScreen(text: String): Rect? =
                    visibleBounds(app) { label, _ -> label != null && text in label }
                fun tapVisible(text: String) =
                    tap(app, checkNotNull(onScreen(text)) { "\"$text\" isn't on the visible page" })
                fun await(text: String): Rect {
                    val deadline = System.currentTimeMillis() + 5_000
                    while (onScreen(text) == null) {
                        check(System.currentTimeMillis() < deadline) { "\"$text\" never came" }
                        app.settle()
                        Thread.sleep(10)
                    }
                    return checkNotNull(onScreen(text))
                }
                assertNotNull(onScreen("And then? 60"), "the chat opens at its end")
                tapVisible("Ravens")
                app.settle()
                tapVisible("Search chats")
                app.settle()
                app.type("naxos ferry")
                await("Take the ferry to Naxos")
                assertNull(onScreen("About you"), "results take the list's place")

                app.type("zzz")
                await("No results")
                assertTrue(app.back(), "back ends the search")
                app.settle()
                assertNotNull(onScreen("About you"))

                tapVisible("Search chats")
                app.settle()
                app.type("ferry")
                tap(app, await("Take the ferry to Naxos"))
                val found = await("Take the ferry to Naxos")
                repeat(30) { app.frame() }
                app.settle()
                assertNotNull(onScreen("Step 31."), "inside the long reply")
                assertTrue(found.width() > 0)
                val at = checkNotNull(onScreen("Take the ferry to Naxos"))
                assertTrue(at.top in 64..760, "between the bars: $at")
                assertNull(onScreen("And then? 60"), "and it stays there")
            }
    }

    @Test
    fun picturesMadeInTheChatOpenFullScreenAndClose() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val mediaDir = Files.createTempDirectory("raven-pictures").toFile()
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
                replace<Ravens>(ravens())
            }
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    // The whole label: a picture's is its prompt, which the message above it repeats.
                    fun onScreen(text: String): Rect? = visibleBounds(app) { label, _ -> label == text }
                    fun await(text: String, there: Boolean = true) {
                        val deadline = System.currentTimeMillis() + 10_000
                        while ((onScreen(text) != null) != there) {
                            check(System.currentTimeMillis() < deadline) { "\"$text\": $there" }
                            app.settle()
                            Thread.sleep(10)
                        }
                    }
                    // Two, so two image workers decode at once.
                    for (what in listOf("a red kite", "a blue heron")) {
                        graph.conversation.send("trigger:image $what")
                        await(what)
                    }
                    tap(app, checkNotNull(onScreen("a blue heron")))
                    await("Close")
                    assertTrue(app.back())
                    await("Close", there = false)
                    assertNotNull(onScreen("a blue heron"), "back in the chat")
                }
        } finally {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
    }

    @Test
    fun startFreshFromTheTopBarLeavesADivider() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val mediaDir = Files.createTempDirectory("raven-fresh").toFile()
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
                replace<Ravens>(ravens())
            }
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    assertNull(onScreen("Start fresh"), "an empty conversation has nothing to clear")
                    graph.conversation.send("Hello")
                    // The reply starts on another thread, so wait for it, not for "nothing streams".
                    val deadline = System.currentTimeMillis() + 10_000
                    fun replied() =
                        !graph.conversation.isStreaming.peek() &&
                            graph.conversation.messages.peek().lastOrNull()?.let {
                                it.role == MessageRole.Assistant &&
                                    it.status.peek() == MessageStatus.Complete
                            } == true
                    while (!replied()) {
                        check(System.currentTimeMillis() < deadline) { "no reply came" }
                        app.settle()
                        Thread.sleep(10)
                    }
                    app.settle()
                    tap(app, checkNotNull(onScreen("Start fresh")) { "no Start fresh button" })
                    app.settle()
                    assertNotNull(onScreen("Started fresh"), "a divider marks where")
                    assertNull(onScreen("Start fresh"), "the button hides until there's something new")
                }
        } finally {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
    }

    /** Ravens in a temporary folder, with the primary already made unless [onboarded] is false. */
    private fun ravens(onboarded: Boolean = true): Ravens =
        Ravens(AgentDirectory(Files.createTempDirectory("raven-smoke").toFile())).apply {
            if (onboarded) createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "")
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
                replace<Ravens>(ravens())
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

                // Cold start: the middle page, the primary raven's empty conversation.
                assertNotNull(onScreen("Hi, I'm Huginn."), "the app opens on the primary's page")
                assertNotNull(onScreen("What can I help with?"))
                assertNull(onScreen("About you"), "the ravens page is off screen")
                // A raven has one conversation: no new-chat button.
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
                assertNotNull(onScreen("Thought"), "Collapsed reasoning trace row must appear")
                // Tapping the collapsed reasoning row expands it to show reasoning text.
                val reasoningSnippet =
                    state.messages.peek().last().thinking.peek().lineSequence().first()
                assertNull(onScreen(reasoningSnippet), "Completed reasoning starts auto-collapsed")
                tapVisible("Thought")
                app.settle()
                assertNotNull(
                    onScreen(reasoningSnippet),
                    "Tapping reasoning row expands its reasoning text",
                )
                tapVisible("Thought")
                app.settle()
                assertNull(onScreen(reasoningSnippet), "Tapping reasoning row again collapses it")
                assertNull(onScreen("New chat"), "a raven's conversation never starts over")
                assertNotNull(
                    visibleBounds(app) { label, info ->
                        info.isClickable && label != null && "Ravens" in label && "Huginn" in label
                    },
                    "the ravens button and the raven's name share one pill",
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

                // Ravens page: the primary with its last message; back returns to the chat.
                tapVisible("Ravens")
                app.settle()
                assertNotNull(
                    onScreen("New raven"),
                    "the ravens page (with its button) is on screen",
                )
                assertNull(onScreen("Primary"), "with one raven there's nothing to tell apart")
                assertNotNull(onScreen("Add one for a job"))
                assertNotNull(onScreen("About you"))
                assertNull(onScreen("Thought"), "the chat page is off screen")
                assertTrue(app.back(), "back from the ravens page is handled")
                app.settle()
                assertNotNull(onScreen("Hello from Raven"), "back returns to the chat page")

                // Media page to the right, and back.
                app.fling(380f, 500f, 40f, 500f)
                app.settle()
                assertNotNull(onScreen("No images yet"))
                assertTrue(app.back())
                app.settle()
                assertNotNull(onScreen("Hello from Raven"))

                // A rightward swipe on the chat belongs to the pager (ravens), not to the route
                // gesture.
                app.drag(40f, 500f, 380f, 500f)
                app.settle()
                assertNotNull(onScreen("New raven"), "swiping right on the chat shows the ravens")

                // Settings sits over the pager: open it from the ravens page, toggle Light, come
                // back.
                tapVisible("Settings")
                app.settle()
                assertNotNull(onScreen("Connect an account to start"), "each row says what it's set to")
                assertNotNull(onScreen("GPT-6 Luna · High effort"))
                tapVisible("Connections")
                app.settle()
                assertNotNull(onScreen("Connect with OpenRouter"))
                assertNotNull(onScreen("Get a key"))
                assertTrue(app.back())
                app.settle()

                tapVisible("Appearance")
                app.settle()
                tapVisible("Light")
                app.settle()
                assertEquals(ThemeMode.Light, settings.theme.peek())
                tapVisible("Teal theme color")
                app.settle()
                assertEquals(ChatAccent.Teal, settings.accent.peek())
                tapVisible("Frosted")
                app.settle()
                assertEquals(GlassLook.Frosted, settings.glass.peek())
                assertTrue(app.back())
                app.settle()
                assertNotNull(onScreen("Light · Teal"), "a row follows its page")

                // Drag it away from mid-screen, iOS-style (the edge belongs to the system on
                // Android 13).
                app.fling(120f, 780f, 400f, 780f)
                app.settle()
                assertNull(onScreen("About Raven"), "a drag from mid-screen dismisses Settings")
                assertNotNull(onScreen("New raven"), "back from Settings shows the ravens again")
            }

        assertEquals(0, subscriberCount(state.messages), "No leaked messages subscribers")
        assertEquals(0, subscriberCount(state.isStreaming), "No leaked isStreaming subscribers")
        assertEquals(0, subscriberCount(state.canStartFresh), "No leaked canStartFresh subscribers")
        assertEquals(0, subscriberCount(settings.theme), "No leaked theme subscribers")
        graph.close()
        process.close()
        mediaDir.deleteRecursively()
    }

    @Test
    fun onboardingMakesThePrimaryAndEachRavenKeepsItsOwnConversation() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val mediaDir = Files.createTempDirectory("raven-onboarding").toFile()
        val ravens = ravens(onboarded = false)
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
                replace<Ravens>(ravens)
            }
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    fun tapVisible(text: String) =
                        tap(app, checkNotNull(onScreen(text)) { "\"$text\" isn't on screen" })
                    fun scrollTo(text: String) {
                        repeat(8) {
                            val r = onScreen(text)
                            if (r != null && r.bottom / app.density <= 891f) return
                            app.drag(200f, 700f, 200f, 300f)
                            app.settle()
                        }
                        val seen = StringBuilder()
                        visibleBounds(app) { label, info ->
                            val r = Rect().also { info.getBoundsInScreen(it) }
                            seen.append("$label ${r.toShortString()} scroll=${info.isScrollable}\n")
                            false
                        }
                        error("couldn't scroll \"$text\" into view:\n$seen")
                    }

                    // First launch: onboarding, and nothing else.
                    assertNotNull(onScreen("Meet Raven"))
                    assertNull(onScreen("Media"))
                    tapVisible("Get started")
                    app.settle()
                    assertNotNull(onScreen("Make it yours"))
                    tapVisible("Owl")
                    tapVisible("Continue")
                    app.settle()
                    assertNotNull(onScreen("What should it call you?"))
                    assertTrue(app.back(), "back returns to the step before")
                    app.settle()
                    tapVisible("Continue")
                    app.settle()
                    tapVisible("Start")
                    app.settle()
                    assertEquals("raven", ravens.primary()?.id)
                    assertEquals("🦉", ravens.primary()?.identity?.avatar)
                    assertNotNull(onScreen("Hi, I'm Raven."), "onboarding opens the primary")
                    graph.conversation.send("Hello")
                    app.settle()
                    assertEquals("raven:raven", graph.conversation.activeConversationId.peek())

                    // A new raven from the ravens page opens its own, empty conversation.
                    tapVisible("Ravens")
                    app.settle()
                    tapVisible("New raven")
                    app.settle()
                    tap(app, checkNotNull(visibleBounds(app) { _, info -> info.isEditable }))
                    app.settle()
                    app.type("Shopper")
                    app.settle()
                    scrollTo("Create raven")
                    tapVisible("Create raven")
                    app.settle()
                    assertNotNull(onScreen("Create Shopper?"), "scope confirmation card appears")
                    tap(
                        app,
                        checkNotNull(
                            visibleBounds(app) { label, info ->
                                info.isClickable && label == "Create"
                            }
                        ) {
                            "no Create button on confirmation card"
                        },
                    )
                    val createDeadline = System.currentTimeMillis() + 5_000L
                    while (ravens.byId("shopper") == null) {
                        check(System.currentTimeMillis() < createDeadline) {
                            "Shopper was not created"
                        }
                        app.settle()
                        Thread.sleep(5)
                    }
                    app.settle()
                    assertNotNull(
                        onScreen("Hi, I'm Shopper."),
                        "a new raven opens its conversation",
                    )
                    assertEquals("raven:shopper", graph.conversation.activeConversationId.peek())
                    assertTrue(graph.conversation.messages.peek().isEmpty())

                    // Deleting the open raven takes its conversation and shows the primary's.
                    tapVisible("Ravens")
                    app.settle()
                    tapVisible("Edit Shopper")
                    app.settle()
                    scrollTo("Delete raven")
                    tapVisible("Delete raven")
                    app.settle()
                    assertNotNull(onScreen("Delete Shopper?"))
                    tap(
                        app,
                        checkNotNull(
                            visibleBounds(app) { label, info ->
                                info.isClickable && label == "Delete"
                            }
                        ) {
                            "no Delete in the dialog"
                        },
                    )
                    app.settle()
                    assertNull(ravens.byId("shopper"))
                    assertNull(
                        graph.conversation.conversations.peek().firstOrNull {
                            it.id == "raven:shopper"
                        }
                    )
                    assertEquals("raven:raven", graph.conversation.activeConversationId.peek())
                    assertEquals("Hello", graph.conversation.messages.peek().first().text.peek())
                }
        } finally {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
    }

    @Test
    fun aRavensStepsShowAndItAsksBeforeWritingAfterOutsideText() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImages = FakeImageBackend(synchronous = true)
        val mediaDir = Files.createTempDirectory("raven-steps").toFile()
        val ravens = ravens()
        val home = ravens.directory.home(checkNotNull(ravens.primary()).id)
        val process = TestProcessHost()
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImages, fakeImages))
                replace<ImageStore>(ImageStore(MediaRepository(store), mediaDir))
                replace<Ravens>(ravens)
            }
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    fun onScreen(text: String): Rect? =
                        visibleBounds(app) { label, _ -> label != null && text in label }
                    // The run reads and writes files on the IO dispatcher.
                    fun waitFor(text: String): Rect {
                        val deadline = System.currentTimeMillis() + 10_000
                        while (true) {
                            // Frames, not settle: a running step shimmers until it's done.
                            app.frames(4)
                            onScreen(text)?.let { return it }
                            check(System.currentTimeMillis() < deadline) { "\"$text\" never showed" }
                            Thread.sleep(5)
                        }
                    }

                    graph.conversation.send("trigger:remember Ada likes tea")
                    waitFor("Save memory/notes.md")
                    waitFor("Done.")
                    assertEquals("Ada likes tea", File(home.workspace, "memory/notes.md").readText())

                    // Its memory index changed outside the app: the next write asks first.
                    File(home.workspace, "memory/INDEX.md").writeText("- notes.md: from somewhere")
                    graph.conversation.send("trigger:remember Ada likes green tea")
                    waitFor("Save memory/notes.md?")
                    assertNotNull(onScreen("Ada likes green tea"), "the card shows what it would save")
                    assertNotNull(onScreen("haven't reviewed"), "and why it asks")
                    assertNull(onScreen("Thinking"), "it's waiting on the person, not thinking")
                    assertTrue(graph.conversation.isStreaming.peek())
                    tap(app, checkNotNull(visibleBounds(app) { label, info -> info.isClickable && label == "Allow" }))
                    val deadline = System.currentTimeMillis() + 10_000
                    while (graph.conversation.isStreaming.peek()) {
                        check(System.currentTimeMillis() < deadline) { "the reply never finished" }
                        app.frames(4)
                        Thread.sleep(5)
                    }
                    app.settle()
                    assertNull(onScreen("Save memory/notes.md?"))
                    assertEquals("Ada likes green tea", File(home.workspace, "memory/notes.md").readText())
                }
        } finally {
            graph.close()
            process.close()
            mediaDir.deleteRecursively()
        }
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
                replace<Ravens>(ravens())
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
                    // A reply is written on another thread, which settle() doesn't wait for.
                    fun await(text: String) {
                        val deadline = System.currentTimeMillis() + 10_000
                        while (onScreen(text) == null) {
                            check(System.currentTimeMillis() < deadline) { "\"$text\" never came" }
                            app.settle()
                            Thread.sleep(5)
                        }
                        app.settle()
                    }

                    graph.conversation.send("Draw a raven")
                    await("Generated image")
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
                    await("No internet connection")
                    val failedUserMsg =
                        graph.conversation.messages.peek().last { it.role == MessageRole.User }
                    assertEquals("Are you online?", failedUserMsg.text.peek())
                    assertEquals(
                        false,
                        graph.conversation.isUserMessageSeen(failedUserMsg.id),
                        "Network-failed turn must not mark the user message Seen",
                    )
                    // Error turn shows exactly one Retry button (inside InlineMessageNotice, not
                    // duplicated in footer).
                    val retryCount =
                        countVisible(app) { label, info ->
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
