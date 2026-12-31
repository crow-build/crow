@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.ApprovalKind
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.FakeModelProvider
import crow.agent.FileAgentEventLog
import crow.agent.FileScopeStore
import crow.agent.GrantDuration
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PendingApproval
import crow.agent.PhonePoolState
import crow.agent.Provenance
import crow.agent.ScopeMode
import crow.agent.ScopeStore
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AgentNotifier
import crow.agent.android.AndroidVaultStore
import crow.inject.createGraph
import crow.lens.LensTheme
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageStatus
import crow.raven.models.ModelCatalog
import crow.raven.notify.RavenNotifications
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityCategory
import crow.raven.safety.ActivityFilter
import crow.raven.safety.ActivityFormatter
import crow.raven.safety.ActivityLogScreen
import crow.raven.safety.CapabilityMeta
import crow.raven.safety.PermissionsMatrixScreen
import crow.raven.safety.ReactiveScopeStore
import crow.raven.settings.SettingsPage
import crow.runtime.TestProcessHost
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryBiometricSecretStore
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.SecretKeyTier
import crow.system.FakeNotifications
import crow.system.NotificationsProcessKey
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Headless UI, integration, ordering, accessibility, and reactive-leak tests for Raven slice R7a2:
 * - Approval card grant durations (`Once` / `For this task` / `Always` only for clean `ScopeGrant`;
 *   tainted, `AlwaysAsk`, and `PhonePoolMissing` stay `Once`/Deny; notification stays Review/Deny).
 * - Simple vs Strict settings mode + one-tap "Make my other ravens ask first" (primary kept).
 * - One-card scope confirmation on raven creation + write-before-publish ordering (never raced by
 *   `RavenReplies` Simple-default seeding).
 * - "Who can do what" matrix (active permissions only, by raven or by permission, no "Allow"
 *   for Shell, screen reader states, live mid-run revocation reaching `AgentRunner`).
 * - Activity log screen (one tap from matrix, `All`/`Actions`/`Approvals` pills only, human
 *   descriptions with zero raw JSON or secrets).
 * - Raven deletion revoking scopes via `AgentHost.forget` and zero subscriber leaks on unmount.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenR7a2Test {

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

    private fun buildGraph(
        dataDir: File = tempDir("raven-r7a2"),
        initialForeground: Boolean = true,
        withPrimary: Boolean = true,
        scopes: ScopeStore? = null,
    ): Pair<TestProcessHost, RavenGraph> {
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImg = FakeImageBackend(synchronous = true)
        if (withPrimary) {
            // On disk before the graph starts. The graph makes its own Ravens over this folder: a
            // replaced one could still be read after the graph closes, which the app's can't.
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens")))
                .createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
        }
        val process = TestProcessHost(initialForeground = initialForeground, dataDir = dataDir.absolutePath)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImg, fakeImg))
                replace<ImageStore>(ImageStore(MediaRepository(store), File(dataDir, "media")))
                if (scopes != null) replace<ScopeStore>(scopes)
            }
        return process to graph
    }

    // --- 1. Simple vs Strict creation card + write-before-publish ordering -----------------------

    @Test
    fun simpleAndStrictCreationCardsWriteScopesBeforeRavenAppearsInRavensList() {
        val (process, graph) = buildGraph()
        try {
            // Start RavenReplies so its ravens.list Simple-default seeding effect is actively running.
            graph.ravenReplies

            // Record the scopes already in ScopeStore at the EXACT instant ravens.list publishes a new id.
            val seenIds = HashSet<String>(graph.ravens.list.peek().map { it.id })
            val scopesAtPublishMoment = HashMap<String, Map<Capability, CapabilityGrantState>>()
            val observerDisposable =
                runWithOwner(process.owner) {
                    effect({ graph.ravens.list.value }) { profiles, _ ->
                        for (p in profiles) {
                            if (seenIds.add(p.id)) {
                                scopesAtPublishMoment[p.id] = graph.scopes.agentScopes(p.id)
                            }
                        }
                    }
                }

            try {
                // 1a. Simple mode: summary shows Files · Timers · Images · Shell (always asks),
                // Permissions lets the user toggle Timers OFF, and scopes are written before publish.
                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        RavenRoot(graph, initialRoute = ChatRoute.EditRaven(null))
                    }
                    .use { app ->
                        app.settle()
                        tap(app, checkNotNull(visibleBounds(app) { _, info -> info.isEditable }))
                        app.settle()
                        app.type("Shopping")
                        app.settle()
                        tapVisible(app, "Create raven")
                        app.settle()

                        assertNotNull(onScreen(app, "Create Shopping?"))
                        assertNotNull(
                            onScreen(app, "Shopping will use: Files · Timers · Images · Shell (always asks)"),
                            "Simple creation card must summarize default capabilities",
                        )
                        assertNotNull(onScreen(app, "Permissions"))
                        assertNotNull(onScreen(app, "Create"))

                        // Expand inline toggles and revoke Timers before creating.
                        tapVisible(app, "Permissions")
                        app.settle()
                        assertNull(onScreen(app, "Camera"), "Reserved R9 capabilities must stay hidden")
                        tapExactClickable(app, "Shell")
                        app.settle()
                        assertNull(
                            visibleBounds(app) { label, info -> info.isClickable && label == "Allow" },
                            "Shell always asks, so its menu must not offer to allow it",
                        )
                        tapExactClickable(app, "Ask first")
                        app.settle()
                        tapExactClickable(app, "Timers")
                        app.settle()
                        tapExactClickable(app, "Off")
                        app.settle()
                        assertNotNull(
                            onScreen(app, "Shopping will use: Files · Images · Shell (always asks)"),
                            "Summary must update live when Timers is toggled off",
                        )

                        tapExactClickable(app, "Create")
                        awaitUiCondition(app) { graph.ravens.byId("shopping") != null }
                    }

                // Scopes were ALREADY written before ravens.list published "shopping"!
                val shoppingAtPublish = assertNotNull(scopesAtPublishMoment["shopping"])
                assertEquals(CapabilityGrantState.Denied, shoppingAtPublish[Capability.Timers])
                assertEquals(CapabilityGrantState.Allowed, shoppingAtPublish[Capability.WorkspaceRead])
                assertEquals(CapabilityGrantState.Allowed, shoppingAtPublish[Capability.WorkspaceWrite])

                // Wait for any async RavenReplies seeding to settle; Denied must never be overwritten.
                Thread.sleep(80L)
                flush()
                assertEquals(
                    CapabilityGrantState.Denied,
                    graph.scopes.grantState("shopping", Capability.Timers),
                )

                // 1b. Strict mode: summary announces Strict Ask-all, and scopes are written as all Ask
                // strictly before ravens.list publishes the new raven (so Simple seeding never races it).
                graph.settings.scopeMode.value = ScopeMode.Strict
                flush()

                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        RavenRoot(graph, initialRoute = ChatRoute.EditRaven(null))
                    }
                    .use { app ->
                        app.settle()
                        tap(app, checkNotNull(visibleBounds(app) { _, info -> info.isEditable }))
                        app.settle()
                        app.type("Banking")
                        app.settle()
                        tapVisible(app, "Create raven")
                        app.settle()

                        assertNotNull(onScreen(app, "Create Banking?"))
                        assertNotNull(
                            onScreen(app, "Banking will ask before using any capability (Strict mode)."),
                            "Strict creation card must state that every capability starts as Ask",
                        )

                        tapExactClickable(app, "Create")
                        awaitUiCondition(app) { graph.ravens.byId("banking") != null }
                    }

                // At the exact publish moment, all 6 active capabilities were already stored as Ask.
                val bankingAtPublish = assertNotNull(scopesAtPublishMoment["banking"])
                assertEquals(RavenScopes.ALL_ASK, bankingAtPublish)

                // Give RavenReplies' IO seeding coroutine time to run; it must NOT overwrite Strict Ask!
                Thread.sleep(100L)
                flush()
                assertEquals(RavenScopes.ALL_ASK, graph.scopes.agentScopes("banking"))
                for (cap in RavenScopes.ACTIVE_CAPABILITIES) {
                    assertEquals(
                        CapabilityGrantState.Ask,
                        graph.scopes.grantState("banking", cap),
                        "Strict raven must keep $cap = Ask after RavenReplies seeding",
                    )
                }
            } finally {
                observerDisposable.dispose()
            }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 2. Settings Simple/Strict + one-tap "Make my other ravens ask first" ----------------------

    @Test
    fun settingsSimpleStrictAndResetAllSpecialistsKeepPrimaryUntouched() {
        val (process, graph) = buildGraph()
        try {
            graph.ravenReplies
            val primary = checkNotNull(graph.ravens.primary())
            val shopping =
                graph.ravens.create(
                    AgentProfile(id = "", identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]))
                )
            awaitCondition {
                graph.scopes.agentScopes(primary.id).isNotEmpty() &&
                    graph.scopes.agentScopes(shopping.id).isNotEmpty()
            }
            assertEquals(ScopeMode.Simple, graph.settings.scopeMode.peek())
            assertEquals(CapabilityGrantState.Allowed, graph.scopes.grantState(shopping.id, Capability.Timers))

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.SettingsSection(SettingsPage.Safety))
                }
                .use { app ->
                    app.settle()
                    scrollTo(app, "Make my other ravens ask first")
                    assertNotNull(onScreen(app, "Ravens"))
                    assertNotNull(onScreen(app, "Who can do what"))

                    // Switch to Strict -> persists in ChatSettings; existing ravens keep their scopes.
                    tapVisible(app, "Strict")
                    app.settle()
                    assertEquals(ScopeMode.Strict, graph.settings.scopeMode.peek())
                    assertEquals(
                        CapabilityGrantState.Allowed,
                        graph.scopes.grantState(shopping.id, Capability.Timers),
                        "Switching to Strict must not alter existing ravens",
                    )

                    // Tap one-tap reset -> specialist becomes all Ask, primary keeps PRIMARY_SIMPLE.
                    tapVisible(app, "Make my other ravens ask first")
                    awaitUiCondition(app) {
                        graph.scopes.grantState(shopping.id, Capability.Timers) == CapabilityGrantState.Ask
                    }
                    assertEquals(RavenScopes.ALL_ASK, graph.scopes.agentScopes(shopping.id))
                    assertEquals(
                        RavenScopes.PRIMARY_SIMPLE,
                        graph.scopes.agentScopes(primary.id),
                        "Reset all specialists must never reset the primary raven",
                    )
                    // The label follows the reset's write, which lands after the scopes do.
                    awaitUiCondition(app) { onScreen(app, "1 raven now asks first") != null }
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 3. Matrix toggle -> ScopeStore Denied reaches a running AgentRunner mid-run -------------

    @Test
    fun matrixToggleRevokesCapabilityLiveAndBlocksRunningAgentRunnerBeforeNextToolCall() {
        val dataDir = tempDir("raven-r7a2-live-revoke")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val primary = checkNotNull(ravens.primary())
        val shopping =
            ravens.create(
                AgentProfile(id = "", identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]))
            )
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = true, dataDir = dataDir.absolutePath)
        val baseScopes = crow.agent.FileScopeStore(RavenScopes.file(process, ravens))
        val reactiveScopes = ReactiveScopeStore(baseScopes, process.owner.coroutineScope, Dispatchers.IO)

        val midRunReached = CountDownLatch(1)
        val releaseTurn1 = CountDownLatch(1)
        val turn2ToolOutput = AtomicReference<String?>()

        val provider =
            FakeModelProvider { req, idx ->
                when (idx) {
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"memory/list.md","content":"milk"}""",
                                    )
                                ),
                        )
                    1 -> {
                        // Mid-run pause AFTER turn 0 wrote a file and BEFORE turn 1 invokes set_timer!
                        midRunReached.countDown()
                        assertTrue(releaseTurn1.await(10, TimeUnit.SECONDS))
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c2",
                                        "set_timer",
                                        """{"label":"Check milk","prompt":"Check milk","in_minutes":5}""",
                                    )
                                ),
                        )
                    }
                    else -> {
                        turn2ToolOutput.set(req.messages.lastOrNull()?.content)
                        ModelResponse("Timer blocked as expected.")
                    }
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
        // Build a dedicated RavenReplies wired with our ReactiveScopeStore so matrix toggles share it.
        val replies =
            RavenReplies(
                process = process,
                ravens = ravens,
                repository = chat.repository,
                store = store,
                settings = chat.settings,
                keys = chat.keys,
                backends = ChatBackends(chat.chat, chat.chat, FakeImageBackend(synchronous = true), FakeImageBackend(synchronous = true)),
                images = null,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
                scopeStore = reactiveScopes,
            )

        try {
            awaitCondition {
                reactiveScopes.agentScopes(shopping.id).isNotEmpty() &&
                    reactiveScopes.agentScopes(primary.id).isNotEmpty()
            }
            assertEquals(CapabilityGrantState.Allowed, reactiveScopes.grantState(shopping.id, Capability.Timers))

            // Kick off Shopping's run and wait until it pauses mid-run before set_timer.
            replies.host.enqueue(
                agentId = shopping.id,
                event = InboxEvent.UserMessage("u1", "Write list then remind me", Provenance.Trusted, 1_000L),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition(message = { "AgentRunner should reach mid-run pause" }) {
                midRunReached.count == 0L
            }

            // Open "Who can do what" focused on Shopping, check UI invariants + TalkBack, and toggle Timers OFF!
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        PermissionsMatrixScreen(
                            ravens = ravens,
                            reactiveScopes = reactiveScopes,
                            initialRavenId = shopping.id,
                            onOpenActivity = {},
                            onBack = {},
                        )
                    }
                }
                .use { app ->
                    awaitUiCondition(app) {
                        stateOf(app, "Timers") == "Allow"
                    }
                    // Every active permission, Shell without an "Allow" it couldn't keep, no R9.
                    assertNotNull(onScreen(app, "Read files"))
                    assertNotNull(onScreen(app, "Write files"))
                    assertNotNull(onScreen(app, "Shell"))
                    assertEquals("Ask first", stateOf(app, "Shell"))
                    assertNotNull(onScreen(app, "Timers"))
                    assertNotNull(onScreen(app, "Images"))
                    assertNotNull(onScreen(app, "Vault"))
                    assertNotNull(onScreen(app, "Phone permissions"))
                    assertNull(onScreen(app, "Camera"), "Reserved R9 capabilities must be hidden")
                    assertNull(onScreen(app, "Browser"), "Reserved R9 capabilities must be hidden")

                    // Turn Timers off mid-run.
                    tapExactClickable(app, "Timers")
                    app.settle()
                    tapExactClickable(app, "Off")
                    awaitUiCondition(app) {
                        baseScopes.grantState(shopping.id, Capability.Timers) == CapabilityGrantState.Denied
                    }

                    // Off isn't for good: "Ask first" is still there to go back to.
                    app.settle()
                    assertEquals("Off", stateOf(app, "Timers"))

                    // The same permission from the other side: by permission, then by raven.
                    tapVisible(app, "By permission")
                    app.settle()
                    tapVisible(app, "Permission,")
                    app.settle()
                    tapExactClickable(app, "Timers")
                    app.settle()
                    assertEquals("Off", stateOf(app, "Shopping"))
                }

            // Release the mid-run latch -> AgentRunner receives set_timer and MUST deny it immediately!
            releaseTurn1.countDown()
            awaitCondition {
                chat.repository.loadMessages(Ravens.conversationId(shopping.id)).lastOrNull()?.status ==
                    MessageStatus.Complete
            }
            val toolMsg = assertNotNull(turn2ToolOutput.get())
            assertTrue(
                "disabled" in toolMsg.lowercase() && "timers" in toolMsg.lowercase(),
                "Mid-run revoked Timers must be refused immediately before execution; got: $toolMsg",
            )
            assertTrue(
                replies.timerStore.list(shopping.id).isEmpty(),
                "Revoked set_timer must not create any timer",
            )
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
    }

    // --- 4. Clean ScopeGrant vs tainted vs AlwaysAsk vs PhonePoolMissing + Notification actions --

    @Test
    fun approvalCardsShowThreeDurationsOnlyForCleanScopeGrantAndForwardDurationToAgentRunner() {
        val dataDir = tempDir("raven-r7a2-approvals")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val strict =
            ravens.create(
                AgentProfile(id = "", identity = AgentIdentity("Strict", "🛡️", Ravens.COLORS[2]))
            )
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = true, dataDir = dataDir.absolutePath)
        val fakeNotifications = FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val baseScopes = crow.agent.FileScopeStore(RavenScopes.file(process, ravens))
        baseScopes.setAgentScopes(strict.id, RavenScopes.ALL_ASK)
        val reactiveScopes = ReactiveScopeStore(baseScopes, process.owner.coroutineScope, Dispatchers.IO)

        val provider =
            FakeModelProvider { _, idx ->
                when (idx) {
                    // Run 1: two consecutive set_timer calls on a clean run -> approve 1st "For this task"
                    // so 2nd runs automatically without asking!
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "set_timer",
                                        """{"label":"First","prompt":"First check","in_minutes":5}""",
                                    ),
                                    ModelToolCall(
                                        "c2",
                                        "set_timer",
                                        """{"label":"Second","prompt":"Second check","in_minutes":10}""",
                                    ),
                                ),
                        )
                    1 -> ModelResponse("Both timers set.")
                    // Run 2: clean sh call -> AlwaysAsk -> only Allow/Deny (no For this task / Always).
                    2 ->
                        ModelResponse(
                            text = "",
                            toolCalls = listOf(ModelToolCall("c3", "sh", """{"command":"echo hi"}""")),
                        )
                    3 -> ModelResponse("Shell handled.")
                    // Run 3: clean write call -> approve "Always" -> persists Allowed in ScopeStore & bumps version!
                    4 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c4a",
                                        "write",
                                        """{"path":"memory/always.md","content":"saved forever"}""",
                                    )
                                ),
                        )
                    5 -> ModelResponse("Saved permanently.")
                    // Run 4: tainted write call -> only Allow/Deny (no For this task / Always).
                    6 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c4",
                                        "write",
                                        """{"path":"memory/tainted.md","content":"from outside"}""",
                                    )
                                ),
                        )
                    else -> ModelResponse("Tainted handled.")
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
                backends = ChatBackends(chat.chat, chat.chat, FakeImageBackend(synchronous = true), FakeImageBackend(synchronous = true)),
                images = null,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
                scopeStore = reactiveScopes,
            )
        val convState =
            crow.raven.conversation.ConversationState(
                repository = chat.repository,
                runner = chat.runner,
                ravenReplies = replies,
                isRavenConversation = { Ravens.ravenIdOf(it) != null },
            )
        val notifications =
            RavenNotifications(
                process = process,
                outboxFile = File(dataDir, "outbox.json"),
                ravens = ravens,
                ravenReplies = replies,
                conversation = convState,
                store = store,
                settings = chat.settings,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
            )

        try {
            val strictConv = Ravens.conversationId(strict.id)
            // Keep app backgrounded during Run 1's pause first to verify notification actions are Review/Deny only.
            process.setForeground(false)
            flush()
            replies.host.enqueue(
                agentId = strict.id,
                event = InboxEvent.UserMessage("u1", "Set two timers", Provenance.Trusted, 1_000L),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { fakeNotifications.posted.keys.any { it.startsWith("apr:") } }
            val notifKey = fakeNotifications.posted.keys.first { it.startsWith("apr:") }
            val notif = fakeNotifications.posted.getValue(notifKey).notification
            assertEquals(
                listOf("Review", "Deny"),
                notif.actions.map { it.label },
                "Approval notification must only offer Review and Deny (never Allow)",
            )

            // Bring app to foreground and open Strict's conversation UI.
            process.setForeground(true)
            convState.open(strictConv)
            flush()

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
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
                .use { app ->
                    app.setReducedMotion(true)
                    // 4a. Clean ScopeGrant shows Once / For this task / Always + Deny.
                    awaitUiCondition(app) { onScreen(app, "For this task") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Once"))
                    assertNotNull(onScreen(app, "For this task"))
                    assertNotNull(onScreen(app, "Always"))
                    assertNotNull(onScreen(app, "Deny"))

                    // Tap "For this task": both c1 and c2 run without asking a second time!
                    tapVisible(app, "For this task")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Both timers set.") != null
                    }
                    app.settle()
                    assertEquals(2, replies.timerStore.list(strict.id).size)
                    // ScopeStore stays Ask (ForThisTask never persists to scopes.json).
                    assertEquals(CapabilityGrantState.Ask, baseScopes.grantState(strict.id, Capability.Timers))

                    // 4b. Clean AlwaysAsk (sh): shows ONLY Allow and Deny (never For this task / Always).
                    baseScopes.setGrantState(strict.id, Capability.WorkspaceShell, CapabilityGrantState.Allowed)
                    convState.send("Run shell")
                    awaitUiCondition(app) { onScreen(app, "Run command?") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Allow"))
                    assertNotNull(onScreen(app, "Deny"))
                    assertNull(onScreen(app, "For this task"), "AlwaysAsk must hide For this task")
                    assertNull(onScreen(app, "Always"), "AlwaysAsk must hide Always")
                    tapExactClickable(app, "Deny")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Shell handled.") != null
                    }
                    app.settle()

                    // 4b2. Clean ScopeGrant approved with "Always": persists Allowed to ScopeStore
                    // and bumps reactiveScopes.version.
                    val versionBeforeAlways = reactiveScopes.version.peek()
                    convState.send("Write always note")
                    awaitUiCondition(app) { onScreen(app, "Save memory/always.md?") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Once"))
                    assertNotNull(onScreen(app, "For this task"))
                    assertNotNull(onScreen(app, "Always"))
                    tapExactClickable(app, "Always")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Saved permanently.") != null
                    }
                    app.settle()
                    assertEquals(
                        CapabilityGrantState.Allowed,
                        baseScopes.grantState(strict.id, Capability.WorkspaceWrite),
                        "Always approval must persist Allowed in ScopeStore",
                    )
                    awaitCondition { reactiveScopes.version.peek() > versionBeforeAlways }

                    // 4c. Tainted run: shows ONLY Allow and Deny (never For this task / Always).
                    replies.host.enqueue(
                        agentId = strict.id,
                        event =
                            InboxEvent.ExternalEvent(
                                id = "ext1",
                                source = "external",
                                text = "Write a note",
                                provenance = Provenance.Untrusted,
                                createdAtMillis = 5_000L,
                            ),
                        wake = true,
                        canStartForeground = true,
                    )
                    awaitUiCondition(app) { onScreen(app, "Save memory/tainted.md?") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Outside content"))
                    assertNotNull(onScreen(app, "Allow"))
                    assertNotNull(onScreen(app, "Deny"))
                    assertNull(onScreen(app, "For this task"), "Tainted card must hide For this task")
                    assertNull(onScreen(app, "Always"), "Tainted card must hide Always")
                    tapExactClickable(app, "Deny")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Tainted handled.") != null
                    }
                }

            // 4d. PhonePoolMissing approval formatting: explains missing device permission, offers
            // Once/Deny with empty grantDurations (no OS grant button in R7).
            val poolPending =
                PendingApproval(
                    approvalId = "apr_pool",
                    runId = "run_pool",
                    callId = "c_pool",
                    toolName = "locate",
                    argumentsJson = "{}",
                    reason = "Missing location",
                    tainted = false,
                    kind = ApprovalKind.PhonePoolMissing,
                    missingCapabilities = setOf(Capability.Location),
                )
            val poolApproval = RavenReplies.approvalFor(poolPending)
            assertEquals(ApprovalKind.PhonePoolMissing, poolApproval.kind)
            assertTrue(poolApproval.grantDurations.isEmpty())
            assertTrue("device permission" in poolApproval.reason.lowercase())
        } finally {
            notifications.close()
            replies.close()
            chat.close()
            process.close()
        }
    }

    // --- 5. Activity log screen: navigation from matrix, 3 pills only, no raw JSON or secrets ----

    @Test
    fun activityLogShowsHumanDescriptionsNeverRawJsonOrSecretsAndFiltersCleanly() {
        val dataDir = tempDir("raven-activity")
        val onDisk = Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens")))
        onDisk.createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
        val shopping =
            onDisk.create(
                AgentProfile(id = "", identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]))
            )
        // Durable events in Shopping's events.wal, including sensitive content & raw JSON. Written
        // before the graph starts: from then on its host is the file's only writer.
        val walFile = File(onDisk.directory.home(shopping.id).root, "events.wal")
        val sampleEntries =
            FileAgentEventLog(walFile, fsync = false).use { log ->
                log.append(AgentEvent.RunStarted("run_1", listOf(1L), 10_000L))
                log.append(
                    AgentEvent.ToolCallRequested(
                        runId = "run_1",
                        callId = "c1",
                        toolName = "write",
                        argumentsJson = """{"path":"memory/x.md","content":"SUPER_SECRET_CONTENT_42"}""",
                        tainted = false,
                        timestampMillis = 10_010L,
                    )
                )
                log.append(
                    AgentEvent.ToolResult(
                        runId = "run_1",
                        callId = "c1",
                        toolName = "write",
                        output = "RAW_TOOL_OUTPUT_SECRET",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = 10_020L,
                    )
                )
                log.append(
                    AgentEvent.ApprovalRequested(
                        approvalId = "apr_sh",
                        runId = "run_1",
                        callId = "c2",
                        toolName = "sh",
                        argumentsJson = """{"command":"echo TOP_SECRET_TOKEN {{vault:visa.cvv}}"}""",
                        reason = "Run command",
                        tainted = false,
                        timestampMillis = 10_030L,
                        kind = ApprovalKind.AlwaysAsk,
                    )
                )
                log.append(
                    AgentEvent.ApprovalResolved(
                        approvalId = "apr_sh",
                        callId = "c2",
                        approved = false,
                        note = "SECRET_NOTE",
                        timestampMillis = 10_040L,
                    )
                )
                log.append(
                    AgentEvent.CapabilityGranted(
                        runId = "run_1",
                        capability = Capability.Timers,
                        duration = GrantDuration.ForThisTask,
                        timestampMillis = 10_050L,
                    )
                )
                log.append(
                    AgentEvent.ApprovalResolved(
                        approvalId = "apr_timer",
                        callId = "c3",
                        approved = true,
                        note = null,
                        timestampMillis = 10_050L,
                    )
                )
                // Ended, so starting the app has nothing to recover and writes nothing more.
                log.append(AgentEvent.RunStopped("run_1", partialText = "", timestampMillis = 10_060L))
                log.readFrom(0L).map { AgentActivityEntry(shopping.id, it.seq, it.event) }
            }

        val (process, graph) = buildGraph(dataDir = dataDir, withPrimary = false)
        try {
            graph.ravenReplies

            // Pure formatter assertions: zero raw JSON, zero secret values.
            val formatted = ActivityFormatter.format(sampleEntries, mapOf(shopping.id to "Shopping"))
            assertTrue(formatted.any { it.description == "Saved memory/x.md" && it.category == ActivityCategory.Action })
            assertTrue(formatted.any { it.description == "Asked to run sh" && it.category == ActivityCategory.Approval })
            assertTrue(formatted.any { it.description == "You allowed Timers for this task" && it.category == ActivityCategory.Approval })
            assertTrue(formatted.any { it.description == "You denied run sh" && it.category == ActivityCategory.Approval })
            for (row in formatted) {
                assertFalse("SUPER_SECRET_CONTENT_42" in row.description)
                assertFalse("RAW_TOOL_OUTPUT_SECRET" in row.description)
                assertFalse("TOP_SECRET_TOKEN" in row.description)
                assertFalse("{{vault:" in row.description)
                assertFalse("{" in row.description, "Activity description must never contain raw JSON: ${row.description}")
            }

            // Navigate via RavenEditorScreen -> "Permissions and activity" -> matrix -> one-tap Activity log!
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.EditRaven(shopping.id))
                }
                .use { app ->
                    app.settle()
                    scrollTo(app, "Permissions and activity")
                    tapVisible(app, "Permissions and activity")
                    app.settle()
                    assertNotNull(onScreen(app, "Who can do what"))
                    assertNotNull(onScreen(app, "Shopping"))

                    // One tap on Shopping's activity row opens its own log.
                    scrollTo(app, "Activity for Shopping")
                    val actBtn =
                        checkNotNull(
                            visibleBounds(app) { label, info ->
                                info.contentDescription?.toString() == "Activity for Shopping" ||
                                    (label != null && "Activity for Shopping" in label)
                            }
                        )
                    tap(app, actBtn)
                    awaitUiCondition(app) { onScreen(app, "Saved memory/x.md") != null }
                    app.settle()

                    assertNotNull(onScreen(app, "Shopping activity"))
                    assertNotNull(onScreen(app, "All"))
                    assertNotNull(onScreen(app, "Actions"))
                    assertNotNull(onScreen(app, "Approvals"))
                    assertNotNull(onScreen(app, "Vault"))
                    assertNotNull(onScreen(app, "Receipts"))

                    assertNotNull(onScreen(app, "Asked to run sh"))
                    assertNotNull(onScreen(app, "You allowed Timers for this task"))
                    assertNull(onScreen(app, "SUPER_SECRET_CONTENT_42"))
                    assertNull(onScreen(app, "TOP_SECRET_TOKEN"))

                    // Filter to Actions only.
                    tapVisible(app, "Actions")
                    app.settle()
                    assertNotNull(onScreen(app, "Saved memory/x.md"))
                    assertNull(onScreen(app, "Asked to run sh"))
                    assertNull(onScreen(app, "You allowed Timers for this task"))

                    // Filter to Approvals only.
                    tapVisible(app, "Approvals")
                    app.settle()
                    assertNull(onScreen(app, "Saved memory/x.md"))
                    assertNotNull(onScreen(app, "Asked to run sh"))
                    assertNotNull(onScreen(app, "You allowed Timers for this task"))

                    // Back to matrix, tap top-bar combined Activity log button.
                    tapVisible(app, "Back")
                    app.settle()
                    val combinedBtn =
                        checkNotNull(visibleBounds(app) { label, _ -> label == "Activity log" })
                    tap(app, combinedBtn)
                    awaitUiCondition(app) { onScreen(app, "Saved memory/x.md") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Activity log"))
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- 6. Deleting a raven revokes scopes via AgentHost.forget + zero signal leaks -------------

    @Test
    fun closingTheGraphWhileARavenIsBeingDeletedStillRevokesItsVaultGrantsAndDeletesItsFolder() {
        val dataDir = tempDir("raven-close-during-delete")
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scopes =
            object : ScopeStore by FileScopeStore(File(dataDir, "scopes.json")) {
                // Holds the host's deletion right before it reaches the vault.
                override fun deleteAgent(agentId: String) {
                    deleting.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        val (process, graph) = buildGraph(dataDir = dataDir, scopes = scopes)
        graph.ravenReplies
        val shopping =
            graph.ravens.create(
                AgentProfile(id = "", identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]))
            )
        val home = graph.ravens.directory.home(shopping.id)
        val vaultDir = graph.vault.dir
        graph.vault.saveItem(
            id = "home-addr",
            kind = VaultItemKind.Address,
            label = "Home",
            fields = mapOf("city" to "Tehran"),
            policy =
                VaultItemPolicy(
                    allowedAgents = setOf(shopping.id),
                    requireApproval = true,
                    requireBiometrics = false,
                ),
            tier = SecretKeyTier.Standard,
        )

        try {
            deleteRaven(graph, shopping.id)
            assertTrue(deleting.await(10, TimeUnit.SECONDS), "deletion never started")
        } finally {
            graph.close()
            process.close()
            release.countDown()
        }

        awaitCondition { !home.exists() }
        AndroidVaultStore(vaultDir, InMemoryBiometricSecretStore(), fsync = false).use {
            assertTrue(it.listDescriptors(shopping.id).isEmpty(), "the deleted raven kept its vault grant")
            assertNotNull(it.descriptor("home-addr"))
        }
    }

    @Test
    fun deletingRavenRevokesScopesViaAgentHostForgetAndLeavingSafetyScreensLeaksZeroSignals() {
        val (process, graph) = buildGraph()
        try {
            graph.ravenReplies
            val shopping =
                graph.ravens.create(
                    AgentProfile(id = "", identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]))
                )
            awaitCondition { graph.scopes.agentScopes(shopping.id).isNotEmpty() }

            // Customize scopes through ReactiveScopeStore, then delete the raven.
            graph.reactiveScopes.setGrantState(shopping.id, Capability.Vault, CapabilityGrantState.Allowed)
            graph.reactiveScopes.setGrantState(shopping.id, Capability.Timers, CapabilityGrantState.Denied)
            val versionBeforeDelete = graph.reactiveScopes.version.peek()

            deleteRaven(graph, shopping.id)
            awaitCondition {
                !graph.ravens.directory.home(shopping.id).exists() &&
                    graph.scopes.agentScopes(shopping.id).isEmpty() &&
                    graph.reactiveScopes.version.peek() > versionBeforeDelete
            }
            assertEquals(CapabilityGrantState.Ask, graph.scopes.grantState(shopping.id, Capability.Vault))

            // Mount and unmount PermissionsMatrixScreen and ActivityLogScreen, then assert zero
            // leaked subscribers on reactiveScopes.version, ravens.list, and settings.scopeMode!
            val showMatrix = signal(true)
            val showActivity = signal(true)
            val baseRavensSubs = subscriberCount(graph.ravens.list)
            val baseVersionSubs = subscriberCount(graph.reactiveScopes.version)
            val baseModeSubs = subscriberCount(graph.settings.scopeMode)

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (showMatrix.value) {
                            PermissionsMatrixScreen(
                                ravens = graph.ravens,
                                reactiveScopes = graph.reactiveScopes,
                                onOpenActivity = {},
                                onBack = {},
                            )
                        }
                        if (showActivity.value) {
                            ActivityLogScreen(
                                ravens = graph.ravens,
                                host = graph.ravenReplies.host,
                                onBack = {},
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    showMatrix.value = false
                    showActivity.value = false
                    app.settle()

                    assertEquals(
                        baseVersionSubs,
                        subscriberCount(graph.reactiveScopes.version),
                        "PermissionsMatrixScreen leaked a subscriber on reactiveScopes.version",
                    )
                    assertEquals(
                        baseRavensSubs,
                        subscriberCount(graph.ravens.list),
                        "Safety screens leaked a subscriber on ravens.list",
                    )
                    assertEquals(
                        baseModeSubs,
                        subscriberCount(graph.settings.scopeMode),
                        "Safety screens leaked a subscriber on settings.scopeMode",
                    )
                }

            // Closing RavenReplies and RavenNotifications releases every ravens.list observer cleanly.
            graph.ravenReplies.close()
            graph.notifications.close()
            assertEquals(0, subscriberCount(graph.ravens.list))
            assertEquals(0, subscriberCount(graph.reactiveScopes.version))
        } finally {
            graph.close()
            process.close()
        }
    }

    // --- Accessibility / headless UI helpers -----------------------------------------------------

    private fun onScreen(app: HeadlessApp, text: String): Rect? =
        visibleBounds(app) { label, _ -> label != null && text in label }

    private fun tap(app: HeadlessApp, r: Rect) =
        app.tap(r.exactCenterX() / app.density, r.exactCenterY() / app.density)

    private fun tapVisible(app: HeadlessApp, text: String) {
        val r = checkNotNull(onScreen(app, text)) { "\"$text\" isn't on screen" }
        tap(app, r)
    }

    /** What a screen reader says the state of the row named [label] is. */
    private fun stateOf(app: HeadlessApp, label: String): String? {
        var state: String? = null
        visibleBounds(app) { text, info ->
            (info.isClickable && text == label).also {
                if (it) state = info.stateDescription?.toString()
            }
        }
        return state
    }

    private fun tapExactClickable(app: HeadlessApp, exactLabel: String) {
        val r =
            checkNotNull(
                visibleBounds(app) { label, info -> info.isClickable && label == exactLabel }
            ) {
                "Clickable \"$exactLabel\" isn't on screen"
            }
        tap(app, r)
    }

    private fun scrollTo(app: HeadlessApp, text: String) {
        repeat(10) {
            val r = onScreen(app, text)
            if (r != null && r.top / app.density > 100f && r.bottom / app.density < 870f) return
            app.drag(200f, 700f, 200f, 280f)
            app.settle()
        }
        error("couldn't scroll \"$text\" into view")
    }

    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    search(childId)?.let { return it }
                }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
