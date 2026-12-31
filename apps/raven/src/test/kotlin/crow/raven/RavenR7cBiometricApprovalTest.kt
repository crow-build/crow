@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AlwaysAskCategory
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.agent.android.AgentHostEvent
import crow.lens.LensTheme
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeImageBackend
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.conversation.ConversationState
import crow.raven.notify.RavenNotifications
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.schema.Schema
import crow.schema.Schemas
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.BiometricAvailability
import crow.system.BiometricResult
import crow.system.BiometricsProcessKey
import crow.system.FakeBiometrics
import crow.system.FakeNotifications
import crow.system.NotificationsProcessKey
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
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
 * End-to-end tests for Raven slice R7c (biometric always-ask approvals, `BiometricApprovalGate`,
 * `NoDeviceLock` refusal, `AgentNotifier` biometric label, `sh` Irreversible badge, and zero
 * reactive leaks; `RAVEN-R7.md` §5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR7cBiometricApprovalTest {

    private data class PayArgs(val to: String, val amount: Int)

    private fun payTool(runs: AtomicInteger): AgentTool<PayArgs> =
        object : AgentTool<PayArgs> {
            override val name: String = "pay"
            override val description: String = "Pays a recipient."
            override val parameters: Schema<PayArgs> =
                Schemas.objectOf {
                    field("to", PayArgs::to, Schemas.string().nonBlank())
                    field("amount", PayArgs::amount, Schemas.int())
                    construct { m -> PayArgs(m["to"] as String, m["amount"] as Int) }
                }
            override val risk: ToolRisk = ToolRisk.SideEffect
            override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.Money

            override suspend fun execute(
                args: PayArgs,
                context: ToolCallContext,
            ): ToolExecutionResult {
                runs.incrementAndGet()
                return ToolExecutionResult("Paid ${args.amount} to ${args.to}.", provenance = Provenance.Trusted)
            }
        }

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
    fun biometricApprovalFlowHandlesCancelErrorScreenLockNoLockNotificationAndProofConsumption() {
        val dataDir = tempDir("raven-r7c-bio")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val primary = checkNotNull(ravens.primary())
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = false, dataDir = dataDir.absolutePath)
        val fakeBiometrics = FakeBiometrics(process).also { process.put(BiometricsProcessKey, it) }
        val fakeNotifications = FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val payRuns = AtomicInteger()

        val provider =
            FakeModelProvider { _, idx ->
                when (idx) {
                    0 ->
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall("c1", "pay", """{"to":"Acme Coffee","amount":24}""")
                                ),
                        )
                    1 -> ModelResponse("Paid Acme Coffee.")
                    2 ->
                        ModelResponse(
                            text = "",
                            toolCalls = listOf(ModelToolCall("c2", "sh", """{"command":"echo hi"}""")),
                        )
                    else -> ModelResponse("Shell declined.")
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
                images = null,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
                extraTools = listOf(payTool(payRuns)),
            )
        val convState =
            ConversationState(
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

        val asks = AtomicInteger()
        replies.host.onRunEvent { _, event ->
            if (event is AgentHostEvent.Logged && event.event is AgentEvent.ApprovalRequested) asks.incrementAndGet()
        }

        try {
            val convId = Ravens.conversationId(primary.id)

            // 1. Trigger biometric approval while backgrounded -> notification says biometric required,
            // and still offers only Review + Deny (never Allow).
            replies.host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u1", "Pay Acme Coffee $24", Provenance.Trusted, 1_000L),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { fakeNotifications.posted.keys.any { it.startsWith("apr:") } }
            val notif = fakeNotifications.posted.values.first { it.notification.id.startsWith("apr:") }.notification
            assertEquals(listOf("Review", "Deny"), notif.actions.map { it.label })
            assertTrue(
                "Biometric confirmation required in app." in notif.text,
                "Biometric approval notification must state biometric confirmation is required: ${notif.text}",
            )

            // 2. Open conversation in foreground.
            process.setForeground(true)
            convState.open(convId)
            flush()
            val mounted = signal(true)

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (mounted.value) {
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
                    awaitUiCondition(app) { onScreen(app, "Confirm with biometrics") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Money"))
                    assertNotNull(onScreen(app, "Deny"))
                    assertNull(onScreen(app, "Allow"))
                    assertNull(onScreen(app, "For this task"))
                    assertNull(onScreen(app, "Always"))

                    // 2a. Cancelled biometric prompt keeps approval pending and runs nothing.
                    fakeBiometrics.nextResults(BiometricResult.Cancelled)
                    tapVisible(app, "Confirm with biometrics")
                    awaitUiCondition(app) {
                        fakeBiometrics.requests.size == 1 &&
                            convState.messages.peek().lastOrNull()?.approval?.peek()?.confirming == false
                    }
                    app.settle()
                    assertEquals(0, payRuns.get())
                    assertNotNull(onScreen(app, "Confirm with biometrics"))
                    // Nothing was sent to the raven: it never had to ask again.
                    Thread.sleep(150L)
                    flush()
                    assertEquals(1, asks.get(), "a cancelled prompt must not send a decision")

                    // 2b. Error from prompt keeps approval pending and shows the feedback message.
                    fakeBiometrics.nextResults(BiometricResult.Error(7, "Too many attempts"))
                    tapVisible(app, "Confirm with biometrics")
                    awaitUiCondition(app) { onScreen(app, "Too many attempts") != null }
                    app.settle()
                    assertEquals(0, payRuns.get())

                    // 2c. Credential-only device swaps button to "Confirm with screen lock".
                    fakeBiometrics.setAvailability(BiometricAvailability.DeviceCredentialOnly)
                    awaitUiCondition(app) { onScreen(app, "Confirm with screen lock") != null }
                    app.settle()
                    assertNull(onScreen(app, "Confirm with biometrics"))

                    // 2d. No screen lock refuses approval, opens security settings, and never downgrades.
                    fakeBiometrics.setAvailability(BiometricAvailability.NoDeviceLock)
                    awaitUiCondition(app) { onScreen(app, "Set a screen lock") != null }
                    app.settle()
                    assertNotNull(
                        onScreen(app, "Set a screen lock in Android Settings to confirm this action.")
                    )
                    assertNull(onScreen(app, "Confirm with screen lock"))
                    assertNull(onScreen(app, "Allow"))

                    tapVisible(app, "Set a screen lock")
                    app.settle()
                    assertEquals(1, fakeBiometrics.securitySettingsOpened)
                    assertEquals(0, payRuns.get())

                    // Even a direct programmatic approve under NoDeviceLock refuses to execute.
                    convState.answer(approved = true)
                    awaitUiCondition(app) {
                        fakeBiometrics.requests.size == 3 &&
                            convState.messages.peek().lastOrNull()?.approval?.peek()?.confirming == false
                    }
                    assertEquals(0, payRuns.get())

                    // 2e. User sets a lock and returns -> availability becomes StrongBiometric -> confirms!
                    fakeBiometrics.setAvailability(BiometricAvailability.StrongBiometric)
                    awaitUiCondition(app) { onScreen(app, "Confirm with biometrics") != null }
                    app.settle()
                    tapVisible(app, "Confirm with biometrics")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Paid Acme Coffee.") != null
                    }
                    app.settle()
                    assertEquals(1, payRuns.get(), "tool must run exactly once after biometric proof")

                    // 3. Non-biometric always-ask tool (sh) shows "Can't be undone" badge + Allow/Deny.
                    replies.scopeStore.setGrantState(
                        primary.id,
                        Capability.WorkspaceShell,
                        CapabilityGrantState.Allowed,
                    )
                    convState.send("Run shell")
                    awaitUiCondition(app) { onScreen(app, "Run command?") != null }
                    app.settle()
                    assertNotNull(onScreen(app, "Can't be undone"))
                    assertNotNull(onScreen(app, "Allow"))
                    assertNull(onScreen(app, "Confirm with biometrics"))
                    tapVisible(app, "Deny")
                    awaitUiCondition(app) {
                        !convState.isStreaming.peek() && onScreen(app, "Shell declined.") != null
                    }

                    // 4. Zero reactive subscriber leaks on unmount.
                    mounted.value = false
                    app.settle()
                    assertEquals(0, subscriberCount(fakeBiometrics.availability))
                }
        } finally {
            notifications.close()
            replies.close()
            chat.close()
            process.close()
        }
    }

    @Test
    fun forgedApprovalDecisionInInboxCannotBypassBiometricGate() {
        val dataDir = tempDir("raven-r7c-forged")
        val ravens =
            Ravens(AgentDirectory(File(File(dataDir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val primary = checkNotNull(ravens.primary())
        val store = ReactiveStore(InMemoryStoreBackend())
        val process = TestProcessHost(initialForeground = true, dataDir = dataDir.absolutePath)
        val payRuns = AtomicInteger()

        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls = listOf(ModelToolCall("c1", "pay", """{"to":"Bob","amount":99}""")),
                    ),
                    ModelResponse("Done."),
                )
            )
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
                images = null,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                providers = { provider },
                extraTools = listOf(payTool(payRuns)),
            )

        try {
            replies.host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u1", "Pay Bob", Provenance.Trusted, 1_000L),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition {
                replies.host.observe(primary.id).peek()?.status == AgentRunStatus.WaitingForApproval
            }
            val pending = assertNotNull(replies.host.observe(primary.id).peek()?.pendingApproval)
            assertTrue(pending.requiresBiometrics)

            // Forge an approving decision directly into AgentHost's inbox without BiometricApprovalGate.
            replies.host.enqueue(
                agentId = primary.id,
                event =
                    InboxEvent.ApprovalDecision(
                        approvalId = pending.approvalId,
                        approved = true,
                        createdAtMillis = 2_000L,
                    ),
                wake = true,
                canStartForeground = true,
            )
            Thread.sleep(150L)
            awaitCondition {
                replies.host.observe(primary.id).peek()?.status == AgentRunStatus.WaitingForApproval
            }
            assertEquals(0, payRuns.get(), "forged inbox approval must never run a biometric tool")
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
    }

    // --- Headless accessibility helpers (same as RavenR7a2Test) ----------------------------------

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
            info.getBoundsInParent(rect)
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
