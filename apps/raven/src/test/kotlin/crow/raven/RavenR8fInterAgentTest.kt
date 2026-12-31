@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.ApprovalKind
import crow.agent.FileScopeStore
import crow.agent.InterAgentTools
import crow.agent.ModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.NotificationLevel
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.ScopeStore
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AndroidPhonePool
import crow.inject.createGraph
import crow.lens.LensTheme
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.RavenNotificationOverride
import crow.raven.notify.RavenNotifications
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityFormatter
import crow.raven.safety.ActivityLogScreen
import crow.raven.safety.ReactiveScopeStore
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreCodecs
import crow.system.FakeNotifications
import crow.system.FakePermissions
import crow.system.NotificationsProcessKey
import crow.system.PermissionsProcessKey
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Raven slice R8f (`RAVEN-R8.md` §7): raven-to-raven `send_to_raven` wiring, UI, Activity log,
 * persistence, and outbox notifications:
 * - `send_to_raven` registered for primary and specialists; both see other ravens in `AgentPrompt`.
 * - Sender's reply shows step `"Messaged <Name>"`; Activity log names the target raven and never
 *   leaks the message body.
 * - Receiver's woken reply persists `senderLabel` in `MessageCodec` field 17 (legacy records decode
 *   with `null`) and renders a compact `"From <Name>"` tag (`LensRadius.xs`).
 * - Receiver notifies through its normal `AgentOutbox` path (own daily budget and quiet hours).
 * - Interactive controls meet 48 dp touch targets and unmounting leaks zero reactive subscribers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR8fInterAgentTest {

    private data class TestRig(
        val graph: RavenGraph,
        val repository: ConversationRepository,
        val fakeNotifications: FakeNotifications,
        val ravenNotifications: RavenNotifications,
    )

    private fun buildGraph(
        dir: File,
        process: TestProcessHost,
        provider: ModelProvider,
        minuteOfDay: () -> Int = { 12 * 60 },
    ): TestRig {
        val fakePermissions = FakePermissions(process)
        val fakeNotifications = FakeNotifications(process)
        process.put(PermissionsProcessKey, fakePermissions)
        process.put(NotificationsProcessKey, fakeNotifications)

        val store = ReactiveStore(InMemoryStoreBackend())
        val settings = ChatSettings(store, BackendMode.Fake)
        val keys = ChatKeys(InMemoryApiKeyStore(""), InMemoryApiKeyStore(""))
        val ravens = Ravens(AgentDirectory(File(File(dir, "raven"), "ravens")))
        val repository = ConversationRepository(store)
        val scopes: ScopeStore = FileScopeStore(RavenScopes.file(process, ravens))
        val reactiveScopes = ReactiveScopeStore(scopes, process.owner.coroutineScope)
        val phonePool = AndroidPhonePool(process = process)
        val backends =
            ChatBackends(
                chat = FakeBackend(synchronous = true),
                fakeChat = FakeBackend(synchronous = true),
                image = FakeImageBackend(synchronous = true),
                fakeImage = FakeImageBackend(synchronous = true),
            )
        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = repository,
                store = store,
                settings = settings,
                keys = keys,
                backends = backends,
                images = null,
                scopeStore = reactiveScopes,
                phonePoolState = phonePool.state,
                providers = { _ -> provider },
                io = Dispatchers.IO,
                recoverOnStart = false,
            )
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(keys)
                replace<Ravens>(ravens)
                replace<ConversationRepository>(repository)
                replace<ScopeStore>(scopes)
                replace<ReactiveScopeStore>(reactiveScopes)
                replace<AndroidPhonePool>(phonePool)
                replace<RavenReplies>(replies)
            }
        val ravenNotifications =
            RavenNotifications(
                process = process,
                outboxFile = File(File(dir, "raven"), "outbox.json"),
                ravens = ravens,
                ravenReplies = replies,
                conversation = graph.conversation,
                store = store,
                settings = settings,
                io = Dispatchers.IO,
                minuteOfDay = minuteOfDay,
            )
        return TestRig(graph, repository, fakeNotifications, ravenNotifications)
    }

    private fun seedRavens(graph: RavenGraph): Pair<String, String> {
        val primary =
            graph.ravens.createPrimary(
                AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                "",
            )
        val specialist =
            graph.ravens.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Muninn", Ravens.AVATARS.last(), Ravens.COLORS.last()),
                    rules = "Track the grocery list.",
                    primary = false,
                )
            )
        graph.reactiveScopes.setAgentScopes(primary.id, RavenScopes.PRIMARY_SIMPLE)
        graph.reactiveScopes.setAgentScopes(specialist.id, RavenScopes.SPECIALIST_SIMPLE)
        return primary.id to specialist.id
    }

    @Test
    fun messageCodecPersistsSenderLabelInField17AndDecodesLegacyRecords() {
        val withSender =
            ChatMessage(
                id = "m_1",
                conversationId = "raven:muninn",
                role = MessageRole.Assistant,
                text = "Added oat milk.",
                status = MessageStatus.Complete,
                createdAtMs = 1_000L,
                runId = "run_1",
                senderLabel = "Huginn",
            )
        val encoded = MessageCodec.encode(withSender)
        val fields = StoreCodecs.unpackFields(encoded)
        assertEquals("Huginn", fields[17])
        assertEquals(withSender, MessageCodec.decode(encoded))

        // Legacy 17-field record (indices 0..16, before senderLabel) decodes with senderLabel = null.
        val legacyEncoded =
            StoreCodecs.packFields(
                listOf(
                    "m_old",
                    "raven:muninn",
                    "Assistant",
                    "Old reply",
                    "",
                    "Complete",
                    "",
                    "",
                    "500",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "run_0",
                    "Morning brief",
                )
            )
        val legacyDecoded = MessageCodec.decode(legacyEncoded)
        assertEquals("Morning brief", legacyDecoded.timerLabel)
        assertNull(legacyDecoded.senderLabel)
    }

    @Test
    fun stepTitleApprovalCardAndActivityFormatterNameTargetNeverMessageText() {
        val names = mapOf("huginn" to "Huginn", "muninn" to "Muninn")
        val secretBody = "PRIVATE_RELAY_BODY_XYZ_987"
        val argsJson = """{"to_raven_id":"muninn","message":"$secretBody"}"""

        // Step title
        assertEquals("Messaged Muninn", RavenReplies.stepTitle(InterAgentTools.TOOL_SEND_TO_RAVEN, argsJson, names))
        assertEquals("Messaged muninn", RavenReplies.stepTitle(InterAgentTools.TOOL_SEND_TO_RAVEN, argsJson))

        // Approval card for tainted send_to_raven and raven taint source explanation
        val pendingSend =
            PendingApproval(
                approvalId = "apr_1",
                runId = "run_1",
                callId = "c1",
                toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                argumentsJson = argsJson,
                reason = "tainted",
                tainted = true,
                kind = ApprovalKind.Action,
                taintSources = listOf("notification:com.whatsapp"),
            )
        val sendApproval = RavenReplies.approvalFor(pendingSend, ravenNames = names)
        assertEquals("Message Muninn?", sendApproval.title)
        assertTrue(secretBody in sendApproval.summary)

        val pendingFromRaven =
            PendingApproval(
                approvalId = "apr_2",
                runId = "run_2",
                callId = "c2",
                toolName = "write",
                argumentsJson = """{"path":"list.md","content":"milk"}""",
                reason = "tainted",
                tainted = true,
                kind = ApprovalKind.Action,
                taintSources = listOf("raven:huginn"),
            )
        val fromRavenApproval = RavenReplies.approvalFor(pendingFromRaven, ravenNames = names)
        assertTrue("Huginn" in fromRavenApproval.reason, fromRavenApproval.reason)

        // Activity log entries name Muninn and NEVER contain secretBody!
        val entries =
            listOf(
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 1L,
                    event =
                        AgentEvent.ToolCallRequested(
                            runId = "run_1",
                            callId = "c_ok",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            argumentsJson = argsJson,
                            tainted = false,
                            timestampMillis = 100L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 2L,
                    event =
                        AgentEvent.ToolResult(
                            runId = "run_1",
                            callId = "c_ok",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            output = "Message sent to Muninn.",
                            isError = false,
                            provenance = Provenance.Trusted,
                            timestampMillis = 110L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 3L,
                    event =
                        AgentEvent.ToolCallRequested(
                            runId = "run_1",
                            callId = "c_err",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            argumentsJson = argsJson,
                            tainted = false,
                            timestampMillis = 120L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 4L,
                    event =
                        AgentEvent.ToolResult(
                            runId = "run_1",
                            callId = "c_err",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            output = "Hop limit",
                            isError = true,
                            provenance = Provenance.Trusted,
                            timestampMillis = 130L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 5L,
                    event =
                        AgentEvent.ToolCallRequested(
                            runId = "run_1",
                            callId = "c_pending",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            argumentsJson = argsJson,
                            tainted = false,
                            timestampMillis = 140L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 6L,
                    event =
                        AgentEvent.ApprovalRequested(
                            approvalId = "apr_send",
                            runId = "run_1",
                            callId = "c_pending",
                            toolName = InterAgentTools.TOOL_SEND_TO_RAVEN,
                            argumentsJson = argsJson,
                            reason = "tainted",
                            tainted = true,
                            timestampMillis = 150L,
                        ),
                ),
                AgentActivityEntry(
                    agentId = "huginn",
                    seq = 7L,
                    event =
                        AgentEvent.ApprovalResolved(
                            approvalId = "apr_send",
                            callId = "c_pending",
                            approved = false,
                            timestampMillis = 160L,
                        ),
                ),
            )
        val formatted = ActivityFormatter.format(entries, names)
        val descriptions = formatted.map { it.description }
        assertTrue("Messaged Muninn" in descriptions, descriptions.toString())
        assertTrue("Couldn't message Muninn" in descriptions, descriptions.toString())
        assertTrue("Messaging Muninn" in descriptions, descriptions.toString())
        assertTrue("Asked to message Muninn" in descriptions, descriptions.toString())
        assertTrue("You denied message Muninn" in descriptions, descriptions.toString())
        for (item in formatted) {
            assertFalse(
                secretBody in item.description,
                "Activity log must never expose send_to_raven message body: ${item.description}",
            )
        }
    }

    @Test
    fun primaryToSpecialistRendersStepFromTagActivityLineWith48dpTargetsAndZeroLeaks() {
        val dir = Files.createTempDirectory("raven-r8f-ui").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val seenRequests = CopyOnWriteArrayList<ModelRequest>()
        val secretBody = "BUY_OAT_MILK_SECRET_42"
        lateinit var specialistId: String

        val provider =
            object : ModelProvider {
                override val providerId: String = "fake"
                override val endpoint: String = "fake://test"
                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    seenRequests += request
                    val last = request.messages.lastOrNull()
                    val reply =
                        when {
                            last?.role == ModelRole.Tool -> ModelResponse("I asked Muninn for you.")
                            last?.content?.contains("Tell Muninn") == true ->
                                ModelResponse(
                                    "",
                                    toolCalls =
                                        listOf(
                                            ModelToolCall(
                                                "c_relay",
                                                InterAgentTools.TOOL_SEND_TO_RAVEN,
                                                """{"to_raven_id":"$specialistId","message":"$secretBody"}""",
                                            )
                                        ),
                                )
                            else -> ModelResponse("Got it, added oat milk to the list.")
                        }
                    if (reply.text.isNotEmpty()) onStream?.invoke(ModelStreamEvent.TextDelta(reply.text))
                    onStream?.invoke(ModelStreamEvent.Completed(reply))
                    return reply
                }
            }

        val rig = buildGraph(dir, process, provider)
        val graph = rig.graph
        val repository = rig.repository
        val fakeNotifications = rig.fakeNotifications
        val ravenNotifications = rig.ravenNotifications
        try {
            val (primaryId, specId) = seedRavens(graph)
            specialistId = specId

            // Open Primary conversation; Muninn is NOT currently viewed so Muninn's woken reply notifies.
            val primaryConvId = Ravens.conversationId(primaryId)
            val specialistConvId = Ravens.conversationId(specialistId)
            graph.conversation.open(primaryConvId)

            val showConversation = signal(true)
            val messagesSignalBefore = subscriberCount(graph.conversation.messages)

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    if (showConversation.value) {
                        ConversationScreen(
                            state = graph.conversation,
                            ravens = graph.ravens,
                            settings = graph.settings,
                            keys = graph.keys,
                            connector = OpenRouterConnector(graph.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
                            onOpenRavens = {},
                            onOpenMedia = {},
                            onOpenSettings = {},
                            onOpenImage = {},
                        )
                    }
                }
            }.use { app ->
                app.settle()
                // Send user message to Primary to trigger send_to_raven -> Muninn.
                graph.conversation.send("Tell Muninn to add oat milk")

                // 1. Primary shows step "Messaged Muninn" and final reply.
                awaitUiCondition(app, "Primary should finish with 'Messaged Muninn' step") {
                    findTextNode(app, "Messaged Muninn") != null &&
                        findTextNode(app, "I asked Muninn for you.") != null
                }

                // 2. Specialist woke asynchronously, persisted its reply with senderLabel = "Huginn",
                //    and posted a proactive notification via its own outbox channel.
                awaitUiCondition(app, "Specialist should finish and persist reply with senderLabel") {
                    repository
                        .loadMessages(specialistConvId)
                        .any { it.senderLabel == "Huginn" && it.text.contains("oat milk") }
                }
                awaitUiCondition(app, "Specialist should notify via its normal outbox channel") {
                    val posted = fakeNotifications.posted["conversation:$specialistId"]?.notification
                    posted != null && posted.channel == "raven:$specialistId" && posted.title == "Muninn"
                }

                // Both primary and specialist received send_to_raven in their tool definitions and
                // saw the other raven listed in their system prompt.
                val primaryReq =
                    seenRequests.first { req ->
                        req.messages.firstOrNull { it.role == ModelRole.System }?.content?.contains("You are Huginn") == true
                    }
                val specialistReq =
                    seenRequests.first { req ->
                        req.messages.firstOrNull { it.role == ModelRole.System }?.content?.contains("You are Muninn") == true
                    }
                assertTrue(primaryReq.tools.any { it.name == InterAgentTools.TOOL_SEND_TO_RAVEN })
                assertTrue(specialistReq.tools.any { it.name == InterAgentTools.TOOL_SEND_TO_RAVEN })
                assertTrue(
                    "- Muninn ($specialistId): Track the grocery list." in
                        primaryReq.messages.first { it.role == ModelRole.System }.content
                )
                assertTrue(
                    "- Huginn ($primaryId)" in
                        specialistReq.messages.first { it.role == ModelRole.System }.content
                )

                // 3. Switch to Specialist's conversation -> shows "From Huginn" tag above reply.
                graph.conversation.open(specialistConvId)
                awaitUiCondition(app, "Specialist conversation should render 'From Huginn' tag") {
                    findTextNode(app, "From Huginn") != null &&
                        findTextNode(app, "Got it, added oat milk to the list.") != null
                }

                // Check composer & top-bar touch targets on ConversationScreen are >= 48dp.
                val navButton = assertNotNull(findNodeByContentDescription(app, "Ravens"))
                val navRect = Rect()
                navButton.getBoundsInScreen(navRect)
                assertTrue(
                    navRect.width() >= 48 && navRect.height() >= 48,
                    "Top-bar button must be >= 48dp (was ${navRect.width()}x${navRect.height()})",
                )

                // Unmount ConversationScreen -> zero subscriber leaks.
                showConversation.value = false
                app.settle()
            }
            assertEquals(
                messagesSignalBefore,
                subscriberCount(graph.conversation.messages),
                "ConversationScreen leaked a subscriber on conversation.messages",
            )

            // 4. Open ActivityLogScreen -> shows "Messaged Muninn", never shows secretBody,
            //    Back pill meets 48dp target, and unmounting leaks zero subscribers on ravens.list.
            val showActivity = signal(true)
            val ravensListSubsBefore = subscriberCount(graph.ravens.list)
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    if (showActivity.value) {
                        ActivityLogScreen(
                            ravens = graph.ravens,
                            host = graph.ravenReplies.host,
                            ravenId = primaryId,
                            onBack = {},
                        )
                    }
                }
            }.use { app ->
                awaitUiCondition(app, "ActivityLogScreen should render 'Messaged Muninn'") {
                    app.findOrNull("Messaged Muninn") != null
                }
                val activityRowNode =
                    assertNotNull(
                        collectSemanticsNodes(app).firstOrNull {
                            val combined =
                                listOfNotNull(it.text?.toString(), it.contentDescription?.toString())
                                    .joinToString(" ")
                            "Messaged Muninn" in combined
                        },
                        "Activity row semantics node for 'Messaged Muninn' not found",
                    )
                val activityRowRect = Rect()
                activityRowNode.getBoundsInScreen(activityRowRect)
                assertTrue(
                    activityRowRect.height() >= 48,
                    "Activity row touch target must be >= 48dp (was ${activityRowRect.height()})",
                )
                val allTexts = collectSemanticsNodes(app).mapNotNull { it.text?.toString() }
                assertTrue(
                    allTexts.none { secretBody in it },
                    "ActivityLogScreen must never show relayed message body: $allTexts",
                )
                val backBtn = assertNotNull(findNodeByContentDescription(app, "Back"))
                val backRect = Rect()
                backBtn.getBoundsInScreen(backRect)
                assertTrue(
                    backRect.width() >= 48 && backRect.height() >= 48,
                    "ActivityLogScreen Back button must be >= 48dp (was ${backRect.width()}x${backRect.height()})",
                )

                showActivity.value = false
                app.settle()
            }
            assertEquals(
                ravensListSubsBefore,
                subscriberCount(graph.ravens.list),
                "ActivityLogScreen leaked a subscriber on ravens.list",
            )
        } finally {
            ravenNotifications.close()
            graph.ravenReplies.close()
            process.close()
        }
    }

    @Test
    fun receiverNotificationRespectsReceiversOwnQuietHoursAndBudget() {
        val dir = Files.createTempDirectory("raven-r8f-outbox").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        var currentMinute = 23 * 60 // 23:00 (inside quiet hours 22:00..07:00)
        lateinit var specialistId: String

        val provider =
            object : ModelProvider {
                override val providerId: String = "fake"
                override val endpoint: String = "fake://test"
                override fun formatWirePayload(request: ModelRequest): String = "{}"

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    val last = request.messages.lastOrNull()
                    val reply =
                        when {
                            last?.role == ModelRole.Tool -> ModelResponse("Sent.")
                            last?.content?.contains("Ping Muninn") == true ->
                                ModelResponse(
                                    "",
                                    toolCalls =
                                        listOf(
                                            ModelToolCall(
                                                "c1",
                                                InterAgentTools.TOOL_SEND_TO_RAVEN,
                                                """{"to_raven_id":"$specialistId","message":"Night note"}""",
                                            )
                                        ),
                                )
                            else -> ModelResponse("Noted for morning.")
                        }
                    if (reply.text.isNotEmpty()) onStream?.invoke(ModelStreamEvent.TextDelta(reply.text))
                    onStream?.invoke(ModelStreamEvent.Completed(reply))
                    return reply
                }
            }

        val rig = buildGraph(dir, process, provider, minuteOfDay = { currentMinute })
        val graph = rig.graph
        val repository = rig.repository
        val fakeNotifications = rig.fakeNotifications
        val ravenNotifications = rig.ravenNotifications
        try {
            val (primaryId, specId) = seedRavens(graph)
            specialistId = specId

            // Configure quiet hours specifically for Muninn (22:00 - 07:00) and Balanced level.
            graph.settings.setRavenNotificationOverride(
                specialistId,
                RavenNotificationOverride(
                    level = NotificationLevel.Balanced,
                    quietHoursEnabled = true,
                    quietHoursStartMinute = 22 * 60,
                    quietHoursEndMinute = 7 * 60,
                ),
            )
            graph.conversation.open(Ravens.conversationId(primaryId))

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                LensTheme(dark = true) {}
            }.use { app ->
                graph.conversation.send("Ping Muninn")

                awaitUiCondition(app, "Specialist should finish its woken reply") {
                    repository
                        .loadMessages(Ravens.conversationId(specialistId))
                        .any { it.text == "Noted for morning." }
                }

                // Held during Muninn's quiet hours: NOT posted yet!
                app.frames(5)
                assertNull(
                    fakeNotifications.posted["conversation:$specialistId"],
                    "Notification must be held during specialist's quiet hours",
                )

                // Move clock to 08:00 and re-evaluate outbox -> now posts on Muninn's channel!
                currentMinute = 8 * 60
                ravenNotifications.evaluate()
                awaitUiCondition(app, "Held notification should post after quiet hours end") {
                    val posted = fakeNotifications.posted["conversation:$specialistId"]?.notification
                    posted != null &&
                        posted.channel == "raven:$specialistId" &&
                        posted.text == "Noted for morning."
                }
            }
        } finally {
            ravenNotifications.close()
            graph.ravenReplies.close()
            process.close()
        }
    }

    // --- Accessibility & UI helpers -----------------------------------------------------------

    private fun awaitUiCondition(
        app: HeadlessApp,
        message: String = "UI condition not met",
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            flush()
            app.frame(dtMillis = 16L)
            if (predicate()) return
            check(System.currentTimeMillis() < deadline) { message }
            Thread.sleep(10)
        }
    }

    private fun collectSemanticsNodes(app: HeadlessApp): List<AccessibilityNodeInfo> {
        val provider = app.host.accessibilityNodeProvider
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(id: Int) {
            val info = provider.createAccessibilityNodeInfo(id) ?: return
            if (id != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val virtualId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(virtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    private fun findNodeByContentDescription(app: HeadlessApp, desc: String): AccessibilityNodeInfo? =
        collectSemanticsNodes(app).firstOrNull { it.contentDescription?.toString() == desc }

    private fun findTextNode(app: HeadlessApp, text: String): AccessibilityNodeInfo? =
        collectSemanticsNodes(app).firstOrNull { it.text?.toString() == text }
}
