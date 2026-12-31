package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.ApprovalKind
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.GrantDuration
import crow.agent.PendingApproval
import crow.agent.TaintSources
import crow.agent.WebSearchResult
import crow.agent.WebSearchTools
import crow.agent.WebSource
import crow.agent.android.AgentHostEvent
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.data.ReplySource
import crow.raven.data.ReplyStep
import crow.raven.data.StepState
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.math.BigDecimal
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * `web_search` in Raven, offline: the first search says what it sends and what it costs, its pages
 * and price stay with the reply, and from then on the conversation counts as having read the web.
 */
@RunWith(RobolectricTestRunner::class)
class RavenWebSearchTest {
    private class Rig {
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(dataDir = Files.createTempDirectory("raven-web-data").toString())
        val ravens =
            Ravens(AgentDirectory(Files.createTempDirectory("raven-web").toFile())).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "")
            }
        val graph =
            createGraph<RavenGraph>(process) {
                val fake = FakeBackend(tokenDelayMs = 0L, synchronous = true)
                val images = FakeImageBackend(synchronous = true)
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                replace<ChatBackends>(ChatBackends(fake, fake, images, images))
            }
        val ravenId = ravens.list.peek().single().id
        val conversationId = Ravens.conversationId(ravenId)
        val logged = CopyOnWriteArrayList<AgentEvent>()
        val unsubscribe =
            graph.ravenReplies.host.onRunEvent { _, event -> if (event is AgentHostEvent.Logged) logged += event.event }

        val reply
            get() = graph.conversation.messages.peek().last()

        fun search(query: String) =
            graph.conversation.send("""trigger:tool web_search {"query":"$query"}""")

        fun close() {
            unsubscribe()
            graph.close()
            process.close()
        }
    }

    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId = AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label = listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) search(childId)?.let { return it }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }

    private fun HeadlessApp.onScreen(text: String): Rect? = visibleBounds(this) { label, _ -> label != null && text in label }

    private fun HeadlessApp.tapOn(text: String) {
        val r = checkNotNull(onScreen(text)) { "'$text' isn't on screen" }
        tap(r.exactCenterX() / density, r.exactCenterY() / density)
        frames(20)
    }

    private fun HeadlessApp.await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Never happened: $what" }
            frames(2)
            Thread.sleep(10)
        }
        frames(3)
    }

    @Test
    fun aSearchAsksShowsItsSourcesAndMakesTheNextOneAskAgain() {
        val rig = Rig()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    rig.graph.conversation.open(rig.conversationId)
                    rig.search("tea prices")
                    app.await("the approval") { rig.reply.approval.peek() != null }

                    val asked = assertNotNull(rig.reply.approval.peek())
                    assertEquals("Search the web?", asked.title)
                    assertTrue("“tea prices”" in asked.summary, asked.summary)
                    assertTrue("credits" in asked.summary, asked.summary)
                    assertTrue(GrantDuration.Always in asked.grantDurations)
                    assertTrue(searchReceipts(rig).isEmpty(), "nothing is sent before the person says yes")

                    rig.graph.conversation.answer(approved = true, grantDuration = GrantDuration.Always)
                    app.await("the reply") { !rig.graph.conversation.isStreaming.peek() }

                    val pages =
                        listOf(
                            ReplySource("Example Domain", "https://example.com/"),
                            ReplySource("Reserved top-level domains and what they are for", "https://www.example.org/reserved"),
                            ReplySource("Example news", "https://news.example.net/today"),
                        )
                    val step = rig.reply.steps.peek().single()
                    assertEquals("Search the web for “tea prices”", step.title)
                    assertEquals(StepState.Done, step.state)
                    assertEquals("3 sources · $0.01", step.detail)
                    assertEquals(pages, step.sources)
                    assertEquals(1, searchReceipts(rig).size, "one search, one receipt")
                    assertEquals(CapabilityGrantState.Allowed, rig.graph.scopes.grantState(rig.ravenId, Capability.WebSearch))

                    // Saved with the reply, not only on screen.
                    val saved = ConversationRepository(rig.store).loadMessages(rig.conversationId).last()
                    assertEquals(pages, saved.steps.single().sources)
                    assertTrue(saved.tainted)
                    assertEquals(listOf(TaintSources.WEB_SEARCH), saved.taintSources)

                    // Pages show on a tap, and a page's link says where it goes before it opens.
                    assertNotNull(app.onScreen("3 sources"))
                    assertNull(app.onScreen("Example news"))
                    app.tapOn("Search the web for")
                    assertNotNull(app.onScreen("Example news"))
                    assertNotNull(app.onScreen("example.org"))
                    app.tapOn("Example news")
                    assertEquals("https://news.example.net/today", rig.graph.conversation.cardConfirm.peek()?.body)
                    rig.graph.conversation.answerCard(confirmed = false)

                    // "Always" doesn't cover a raven that has read the web: a page may have asked for it.
                    rig.search("more tea")
                    app.await("the second approval") { rig.reply.approval.peek() != null }
                    val again = assertNotNull(rig.reply.approval.peek())
                    assertTrue(again.untrusted)
                    assertTrue(again.grantDurations.isEmpty())
                    assertTrue("web search results" in again.reason, again.reason)
                    assertEquals(1, searchReceipts(rig).size)
                }
        } finally {
            rig.close()
        }
    }

    @Test
    fun aFailedSearchHasNoSources() {
        val rig = Rig()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = rig.process) { RavenRoot(rig.graph) }
                .use { app ->
                    app.settle()
                    rig.graph.scopes.setGrantState(rig.ravenId, Capability.WebSearch, CapabilityGrantState.Allowed)
                    rig.graph.conversation.open(rig.conversationId)
                    rig.search("trigger:credits")
                    app.await("the reply") { rig.reply.steps.peek().singleOrNull()?.state == StepState.Failed }
                    app.await("the end") { !rig.graph.conversation.isStreaming.peek() }
                    assertEquals("", rig.reply.steps.peek().single().detail)
                    assertFalse(rig.reply.tainted.peek(), "a failure brings nothing in from outside")
                }
        } finally {
            rig.close()
        }
    }

    private fun searchReceipts(rig: Rig) =
        rig.logged.filterIsInstance<AgentEvent.PrivacyReceiptRecorded>().filter {
            it.receipt.destination == "fake://web-search"
        }

    @Test
    fun everyRavenStartsByAsking() {
        assertTrue(Capability.WebSearch in RavenScopes.ACTIVE_CAPABILITIES)
        for (scopes in listOf(RavenScopes.PRIMARY_SIMPLE, RavenScopes.SPECIALIST_SIMPLE, RavenScopes.ALL_ASK)) {
            assertEquals(CapabilityGrantState.Ask, scopes[Capability.WebSearch])
        }
    }

    @Test
    fun theApprovalShowsTheWholeQueryBecauseItLeavesThePhone() {
        val query = "a".repeat(WebSearchTools.MAX_QUERY_LENGTH - 6) + " END42"
        val shown =
            RavenReplies.approvalFor(
                PendingApproval(
                    approvalId = "a1",
                    runId = "r1",
                    callId = "c1",
                    toolName = WebSearchTools.TOOL_WEB_SEARCH,
                    argumentsJson = """{"query":"$query"}""",
                    tainted = true,
                    reason = "",
                    kind = ApprovalKind.Action,
                    taintSources = listOf(TaintSources.WEB_SEARCH),
                )
            )
        assertTrue("END42" in shown.summary, shown.summary)
        assertTrue(shown.reason.startsWith("It read web search results in this conversation"), shown.reason)
    }

    @Test
    fun aSearchSaysHowManyPagesAndWhatItCost() {
        fun detail(pages: Int, cost: String?) =
            RavenReplies.searchDetail(
                WebSearchResult("a", List(pages) { WebSource("t", "https://a.example/$it") }, cost?.let(::BigDecimal))
            )
        assertEquals("5 sources · $0.02", detail(5, "0.0151"))
        assertEquals("1 source · <$0.01", detail(1, "0.0071"))
        assertEquals("No sources", detail(0, null))
        assertEquals("2 sources", detail(2, "0"), "a key of the person's own costs OpenRouter credits nothing")
    }

    @Test
    fun sourcesAreStoredWithTheStepAndOldStepsStillRead() {
        val steps =
            listOf(
                ReplyStep("Read a|b", StepState.Done),
                ReplyStep(
                    "Search the web for “x”",
                    StepState.Done,
                    detail = "1 source",
                    sources = listOf(ReplySource("Tabs\tand\nlines | \"quotes\"", "https://a.example/?q=1|2")),
                ),
            )
        val message = ChatMessage("a1", "raven:huginn", MessageRole.Assistant, "Hi", steps = steps)
        assertEquals(steps, MessageCodec.decode(MessageCodec.encode(message)).steps)

        val tabbed = message.copy(steps = listOf(ReplyStep("a\tb")))
        assertEquals(listOf(ReplyStep("a b")), MessageCodec.decode(MessageCodec.encode(tabbed)).steps)
    }

    @Test
    fun stepsRebuiltFromTheRunKeepWhatTheSearchFound() {
        val found = ReplyStep("Search", StepState.Done, "c1", "1 source", listOf(ReplySource("t", "https://a.example/")))
        val rebuilt = listOf(ReplyStep("Search", StepState.Done, "c1"), ReplyStep("Save x", StepState.Running, "c2"))
        assertEquals(listOf(found, rebuilt[1]), RavenReplies.keepResults(rebuilt, listOf(found)))
        assertEquals(rebuilt, RavenReplies.keepResults(rebuilt, listOf(ReplyStep("Other", detail = "1 source"))))
    }
}
