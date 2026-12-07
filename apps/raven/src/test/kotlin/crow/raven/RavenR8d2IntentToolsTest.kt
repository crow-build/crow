package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AlwaysAskCategory
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.IntentBackend
import crow.agent.IntentLaunch
import crow.agent.IntentRequest
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.ScopeMode
import crow.agent.android.AgentActivityEntry
import crow.raven.conversation.ReplyApproval
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityFormatter
import crow.raven.safety.CapabilityMeta
import crow.runtime.TestProcessHost
import crow.signals.flush
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Raven slice R8d2 (`RAVEN-R8.md` §5): ravens get the intent tools, approvals say which app opens,
 * and the Activity log never repeats a phone number, address or draft.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR8d2IntentToolsTest {

    private class FakeIntents(@Volatile var foreground: Boolean = true) : IntentBackend {
        val launched = CopyOnWriteArrayList<IntentRequest>()

        override val isForeground: Boolean
            get() = foreground

        override suspend fun launch(request: IntentRequest): IntentLaunch {
            launched += request
            return IntentLaunch.Opened()
        }
    }

    @Test
    fun thePrimaryRavenMayOpenAppsWhileSpecialistsAskAndStrictAsksEverywhere() {
        assertTrue(Capability.Intents in RavenScopes.ACTIVE_CAPABILITIES)
        assertEquals(CapabilityGrantState.Allowed, RavenScopes.PRIMARY_SIMPLE[Capability.Intents])
        assertEquals(CapabilityGrantState.Ask, RavenScopes.SPECIALIST_SIMPLE[Capability.Intents])
        assertEquals(CapabilityGrantState.Ask, RavenScopes.proposedFor(ScopeMode.Strict)[Capability.Intents])
        assertEquals("Open apps", CapabilityMeta.label(Capability.Intents))
        assertTrue(
            "Apps" in CapabilityMeta.formatCreationSummary("Huginn", RavenScopes.PRIMARY_SIMPLE, ScopeMode.Simple)
        )
    }

    @Test
    fun approvalsSayWhatOpensAndShowTheDetailsThePersonConfirms() {
        fun approval(tool: String, args: String): ReplyApproval =
            RavenReplies.approvalFor(
                PendingApproval(
                    approvalId = "apr_1",
                    runId = "run_1",
                    callId = "c1",
                    toolName = tool,
                    argumentsJson = args,
                    reason = "",
                    tainted = false,
                )
            )

        approval("set_alarm", """{"hour":7,"minute":5,"label":"Gym","days":["MONDAY","FRIDAY"]}""").run {
            assertEquals("Set an alarm for 07:05?", title)
            assertEquals("“Gym” · Mon Fri · The clock app adds it and shows it.", summary)
        }
        assertEquals("Start a 1 h 30 s countdown?", approval("set_countdown", """{"seconds":3630}""").title)
        approval("dial_number", """{"number":"+1 555 0100"}""").run {
            assertEquals("Fill in the dialer with +1 555 0100?", title)
            assertEquals("Opens the dialer. You place the call yourself.", summary)
        }
        approval("compose_email", """{"to":["a@example.com"],"subject":"Hi","body":"See you"}""").run {
            assertEquals("Draft an email to a@example.com?", title)
            assertEquals("Hi — See you", summary)
        }
        assertEquals("Open maps for “coffee”?", approval("open_maps", """{"query":"coffee"}""").title)
        assertEquals("Open maps for 52.52, 13.405?", approval("open_maps", """{"latitude":52.52,"longitude":13.405}""").title)
        assertEquals("Open Wifi settings?", approval("open_settings", """{"page":"Wifi"}""").title)
        assertEquals("Draft “Lunch”?", approval("insert_calendar_event", """{"title":"Lunch","start":"2026-12-08T12:00"}""").title)
        assertEquals("Share this text?", approval("share_text", """{"text":"hello"}""").title)
        assertEquals("Open Maps?", approval("open_app", """{"name":"Maps"}""").title)
    }

    @Test
    fun theActivityLogNamesTheActionButNeverItsDetails() {
        val number = "+1 555 0100"
        val args = """{"number":"$number"}"""
        val entries =
            listOf(
                AgentActivityEntry(
                    "huginn",
                    1,
                    AgentEvent.ToolCallRequested(
                        runId = "r",
                        callId = "c",
                        toolName = "dial_number",
                        argumentsJson = args,
                        tainted = false,
                        timestampMillis = 1,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    2,
                    AgentEvent.ToolResult(
                        runId = "r",
                        callId = "c",
                        toolName = "dial_number",
                        output = "Opened the dialer with $number.",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = 2,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    3,
                    AgentEvent.ToolCallRequested(
                        runId = "r",
                        callId = "c2",
                        toolName = "open_maps",
                        argumentsJson = """{"query":"12 Secret Lane"}""",
                        tainted = false,
                        timestampMillis = 3,
                    ),
                ),
            )
        val rows = ActivityFormatter.format(entries, mapOf("huginn" to "Huginn")).map { it.description }
        assertEquals(listOf("Opened the dialer", "Opening maps"), rows)
        assertTrue(rows.none { "555" in it || "Secret" in it }, rows.toString())
    }

    @Test
    fun aRavenOnScreenSetsAnAlarmAndADraftInYourNameAlwaysAsks() {
        val intents = FakeIntents()
        val alarm =
            ModelResponse(
                text = "",
                toolCalls = listOf(ModelToolCall("c1", "set_alarm", """{"hour":7,"minute":30,"label":"Gym"}""")),
            )
        withRaven(intents, listOf(alarm, ModelResponse("Alarm set."))) { provider, replies, convId ->
            awaitCondition { intents.launched.isNotEmpty() }
            assertEquals(listOf<IntentRequest>(IntentRequest.SetAlarm(7, 30, "Gym", emptyList())), intents.launched)
            val offered = provider.recordedRequests.first().tools.map { it.name }.toSet()
            assertTrue(
                offered.containsAll(
                    setOf(
                        "set_alarm", "set_countdown", "insert_calendar_event", "compose_email", "share_text",
                        "dial_number", "open_maps", "open_app", "open_settings",
                    )
                ),
                offered.toString(),
            )
            assertEquals(null, replies.activeMessage(convId)?.approval?.peek())
        }

        val dial =
            ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "dial_number", """{"number":"555 0100"}""")))
        withRaven(FakeIntents(), listOf(dial)) { _, replies, convId ->
            awaitCondition { replies.activeMessage(convId)?.approval?.peek() != null }
            val card = assertNotNull(replies.activeMessage(convId)?.approval?.peek())
            assertEquals(AlwaysAskCategory.ActingAsPerson, card.alwaysAskCategory)
            assertEquals(emptyList(), card.grantDurations, "a draft in your name is allowed once at a time")
            assertFalse(card.requiresBiometrics)
        }
    }

    @Test
    fun aRavenInTheBackgroundAsksBeforeOpeningAnApp() {
        val intents = FakeIntents(foreground = false)
        val alarm =
            ModelResponse(text = "", toolCalls = listOf(ModelToolCall("c1", "set_alarm", """{"hour":7,"minute":30}""")))
        withRaven(intents, listOf(alarm)) { _, replies, convId ->
            awaitCondition { replies.activeMessage(convId)?.approval?.peek() != null }
            val card = assertNotNull(replies.activeMessage(convId)?.approval?.peek())
            assertEquals(AlwaysAskCategory.OpensApp, card.alwaysAskCategory)
            assertEquals("Set an alarm for 07:30?", card.title)
            assertTrue(intents.launched.isEmpty())
        }
    }

    @Test
    fun withoutAnIntentBackendRavensAreNotOfferedTheTools() {
        withRaven(null, listOf(ModelResponse("Hi."))) { provider, _, _ ->
            awaitCondition { provider.recordedRequests.isNotEmpty() }
            assertTrue(provider.recordedRequests.first().tools.none { it.name == "set_alarm" })
        }
    }

    private fun withRaven(
        intents: IntentBackend?,
        responses: List<ModelResponse>,
        check: (FakeModelProvider, RavenReplies, String) -> Unit,
    ) {
        val dir = Files.createTempDirectory("raven-r8d2").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        // The primary raven: its Simple defaults allow Intents (a specialist's ask first).
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val provider = FakeModelProvider(responses)
        val chat =
            TestChat(
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                intents = intents,
            )
        val replies = assertNotNull(chat.ravenReplies)
        try {
            replies.host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u1", "Do it", createdAtMillis = 100L),
            )
            check(provider, replies, Ravens.conversationId(primary.id))
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            if (System.currentTimeMillis() >= deadline) throw AssertionError("Condition not met within ${timeoutMs}ms")
            Thread.sleep(10L)
        }
    }
}
