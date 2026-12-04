@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens.agent

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import crow.agent.Provenance
import crow.agent.ui.ApprovalDecision
import crow.agent.ui.MessageRole
import crow.agent.ui.MessageStatus
import crow.agent.ui.TaskStatus
import crow.agent.ui.TaskStep
import crow.agent.ui.TraceState
import crow.agent.ui.TraceStatus
import crow.lens.LensTheme
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless UI, dark-theme, shimmer, accessibility, and reactive-leak tests for `:crow-lens-agent`.
 */
@RunWith(RobolectricTestRunner::class)
class LensAgentComponentsTest {

    @Test
    fun agentMessageUserBubbleAndAssistantFooterCopyRetryBehavior() {
        var userCopied = 0
        var userEdited = 0
        var assistantCopied = 0
        var retried = 0

        headless(widthDp = 400, heightDp = 700, density = 1f) {
                LensTheme(dark = true) {
                    Column(Modifier.padding(16.dp)) {
                        AgentMessage(
                            role = MessageRole.User,
                            status = MessageStatus.Seen,
                            onCopy = { userCopied++ },
                            onEdit = { userEdited++ },
                            showUserActionsOnTap = true,
                        ) {
                            Text("Hello from user")
                        }
                        AgentMessage(
                            role = MessageRole.User,
                            status = MessageStatus.Sent,
                        ) {
                            Text(
                                "A very long user prompt that should wrap cleanly inside the 85 percent width cap on every Android phone screen"
                            )
                        }
                        AgentMessage(
                            role = MessageRole.Assistant,
                            status = MessageStatus.Failed,
                            showFooter = true,
                            onCopy = { assistantCopied++ },
                            onRetry = { retried++ },
                        ) {
                            AgentMessageText("Assistant reply text")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                // User bubble sits right-aligned and starts with actions hidden until tapped.
                val userBounds = app.find("Hello from user")
                assertTrue(
                    userBounds.left > 100f,
                    "user bubble should be right-aligned (left=${userBounds.left})",
                )
                val longBubble =
                    app.find(
                        "A very long user prompt that should wrap cleanly inside the 85 percent width cap on every Android phone screen"
                    )
                assertTrue(
                    longBubble.width <= 368f * 0.85f + 1f,
                    "long user bubble must cap at <= 85% of available width (width=${longBubble.width})",
                )
                assertNull(app.findOrNull("Edit"), "user actions stay hidden until bubble tap")

                // Assistant footer Copy & Retry are visible immediately with >= 32 dp visual box.
                val copyBtn = app.find("Copy")
                val retryBtn = app.find("Retry")
                assertTrue(copyBtn.width >= 32f)
                assertTrue(retryBtn.width >= 32f)

                // Tapping Copy switches label to "Copied" and fires callback.
                app.tap("Copy")
                app.settle()
                assertEquals(1, assistantCopied)
                assertNotNull(app.findOrNull("Copied"))

                // Tapping Retry fires callback.
                app.tap("Retry")
                app.settle()
                assertEquals(1, retried)

                // Tapping user bubble reveals Edit & Copy actions.
                app.tap("Hello from user")
                app.settle()
                assertNotNull(app.findOrNull("Edit"))
                app.tap("Edit")
                app.settle()
                assertEquals(1, userEdited)
                assertEquals(0, userCopied)
            }
    }

    @Test
    fun lensReasoningBlockAutoOpenAutoCloseAndManualOverride() {
        val reasoning = signal("")
        val isStreaming = signal(true)
        val state = TraceState()

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        ReasoningBlock(
                            reasoning = reasoning.value,
                            isStreaming = isStreaming.value,
                            durationSeconds = 9,
                            state = state,
                        )
                    }
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()
                assertNotNull(app.findOrNull("Thinking"))
                assertFalse(state.isExpanded)

                reasoning.value = "Weighing options carefully."
                app.settle()
                assertTrue(state.isExpanded)
                assertNotNull(app.findOrNull("Weighing options carefully."))

                isStreaming.value = false
                app.settle()
                assertFalse(state.isExpanded)
                assertNotNull(app.findOrNull("Thought for 9s"))
                assertNull(app.findOrNull("Weighing options carefully."))

                // Manual tap re-opens and displays reasoning text.
                app.tap("Thought for 9s")
                app.settle()
                assertTrue(state.isExpanded)
                assertNotNull(app.findOrNull("Weighing options carefully."))
            }
    }

    @Test
    fun lensToolCallRowAndTraceRowShimmerAndExpandMonospaceDetails() {
        val status = signal(TraceStatus.Running)
        val result = signal<String?>(null)

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme(dark = true) {
                    Column(Modifier.padding(16.dp)) {
                        ToolCallRow(
                            toolName = "web_search",
                            status = status.value,
                            description = "crow.build",
                            arguments = """{"q":"crow signals"}""",
                            result = result.value,
                        )
                    }
                }
            }
            .use { app ->
                // While running, shimmer + ActivityIndicator keep animating pixels across frames.
                app.frames(2)
                val runningA = app.captureBitmap()
                app.frames(20)
                val runningB = app.captureBitmap()
                assertFalse(
                    runningA.sameAs(runningB),
                    "running ToolCallRow must animate spinner and shimmering title",
                )

                // Complete -> settles cleanly (no continuous animation frames left).
                result.value = "Found 4 matches"
                status.value = TraceStatus.Completed
                app.settle()

                app.tap("web_search")
                app.settle()
                assertNotNull(app.findOrNull("Arguments"))
                assertNotNull(app.findOrNull("""{"q":"crow signals"}"""))
                assertNotNull(app.findOrNull("Result"))
                assertNotNull(app.findOrNull("Found 4 matches"))
            }
    }

    @Test
    fun lensTaskCardAndApprovalCardRenderAndResolveAcrossThemes() {
        val decision = signal(ApprovalDecision.Pending)
        val approvalEnabled = signal(false)
        val taskState = TraceState()
        var approved = 0
        var denied = 0

        headless(widthDp = 400, heightDp = 800, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        TaskCard(
                            title = "Organize receipts",
                            status = TaskStatus.Completed,
                            summary = "2 of 2 steps",
                            progress = 1f,
                            steps =
                                listOf(
                                    TaskStep("1", "Scan inbox", TraceStatus.Completed, "200ms"),
                                    TaskStep("2", "Export CSV", TraceStatus.Completed, "80ms"),
                                ),
                            state = taskState,
                        )
                        ApprovalCard(
                            title = "Send payment",
                            actionSummary = "Pay $24.00 to Acme Coffee",
                            onApprove = {
                                approved++
                                decision.value = ApprovalDecision.Approved
                            },
                            onDeny = {
                                denied++
                                decision.value = ApprovalDecision.Denied
                            },
                            decision = decision.value,
                            provenance = Provenance.Untrusted,
                            enabled = approvalEnabled.value,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()

                // Expand TaskCard steps.
                app.tap("Organize receipts")
                app.settle()
                assertNotNull(app.findOrNull("Scan inbox"))
                assertNotNull(app.findOrNull("Export CSV"))

                // Untrusted badge and buttons visible on ApprovalCard.
                assertNotNull(app.findOrNull("Untrusted source"))
                assertNotNull(app.findOrNull("Approve"))
                assertNotNull(app.findOrNull("Deny"))

                // Disabled while pending ignores taps.
                app.tap("Approve")
                app.tap("Deny")
                app.settle()
                assertEquals(0, approved)
                assertEquals(0, denied)

                // Live dark theme switch + enable stays healthy.
                approvalEnabled.value = true
                app.setDarkTheme(true)
                app.settle()

                app.tap("Deny")
                app.settle()
                assertEquals(0, approved)
                assertEquals(1, denied)
                assertEquals(ApprovalDecision.Denied, decision.value)
                assertNotNull(app.findOrNull("Denied"))
                assertNull(app.findOrNull("Approve"))
            }
    }

    @Test
    fun lensMessageStatusIndicatorShowsAllStatesAndInlineRetry() {
        val status = signal(MessageStatus.Sent)
        var retried = 0

        headless(widthDp = 400, heightDp = 300, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        MessageStatusIndicator(
                            status = status.value,
                            showTextForDelivery = true,
                            onRetry = { retried++ },
                        )
                    }
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()
                assertNotNull(app.findOrNull("Sent"))

                status.value = MessageStatus.WaitingForNetwork
                app.settle()
                assertNotNull(app.findOrNull("Waiting for network"))

                status.value = MessageStatus.Seen
                app.settle()
                assertNotNull(app.findOrNull("Seen"))

                status.value = MessageStatus.Working
                app.settle()
                assertNotNull(app.findOrNull("Working"))

                status.value = MessageStatus.Failed
                app.settle()
                assertNotNull(app.findOrNull("Failed"))
                app.tap("Retry")
                app.settle()
                assertEquals(1, retried)

                status.value = MessageStatus.Stopped
                app.settle()
                assertNotNull(app.findOrNull("Stopped"))
            }
    }

    @Test
    fun markdownDefaultsAdaptToDarkModeAndRendererHookWorks() {
        val dark = signal(false)
        var lightBg = 0
        var darkBg = 0

        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme(dark = dark.value) {
                    val style = LensAgentMarkdownDefaults.style()
                    if (dark.value) darkBg = style.colors.codeBlockBackground
                    else lightBg = style.colors.codeBlockBackground
                    AgentMessageText(
                        text = "**bold**",
                        renderer = { raw, _ -> Text("RENDERED:$raw") },
                    )
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("RENDERED:**bold**"))
                dark.value = true
                app.settle()
                assertNotEquals(lightBg, darkBg)
            }
    }

    @Test
    fun zeroReactiveLeaksOnUnmountAcrossLensAgentComponents() {
        val mounted = signal(true)
        val status = signal(MessageStatus.Working)
        val traceStatus = signal(TraceStatus.Running)
        val reasoning = signal("Thinking...")
        val streaming = signal(true)
        val taskStatus = signal(TaskStatus.Running)
        val decision = signal(ApprovalDecision.Pending)
        val provenance = signal(Provenance.Untrusted)
        val text = signal("Hello")

        headless(widthDp = 400, heightDp = 900, density = 1f) {
                LensTheme(dark = true) {
                    if (mounted.value) {
                        Column(Modifier.padding(16.dp)) {
                            AgentMessage(
                                role = MessageRole.Assistant,
                                status = status.value,
                                onCopy = {},
                                onRetry = {},
                                traces = {
                                    TraceRow(
                                        title = "Running step",
                                        status = traceStatus.value,
                                        hasDetails = true,
                                        details = { Text("detail") },
                                    )
                                    ReasoningBlock(
                                        reasoning = reasoning.value,
                                        isStreaming = streaming.value,
                                    )
                                    ToolCallRow(
                                        toolName = "read_file",
                                        status = traceStatus.value,
                                        arguments = """{"path":"README.md"}""",
                                    )
                                },
                                statusSlot = { s -> MessageStatusIndicator(status = s) },
                            ) {
                                AgentMessageText(text = text.value, isStreaming = streaming.value)
                                TaskCard(
                                    title = "Research",
                                    status = taskStatus.value,
                                    steps = listOf(TaskStep("1", "Scan", TraceStatus.Running)),
                                )
                                ApprovalCard(
                                    title = "Run command",
                                    actionSummary = "Execute script",
                                    onApprove = {},
                                    onDeny = {},
                                    decision = decision.value,
                                    provenance = provenance.value,
                                )
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                mounted.value = false
                app.settle()

                assertEquals(0, subscriberCount(status), "status leaked")
                assertEquals(0, subscriberCount(traceStatus), "traceStatus leaked")
                assertEquals(0, subscriberCount(reasoning), "reasoning leaked")
                assertEquals(0, subscriberCount(streaming), "streaming leaked")
                assertEquals(0, subscriberCount(taskStatus), "taskStatus leaked")
                assertEquals(0, subscriberCount(decision), "decision leaked")
                assertEquals(0, subscriberCount(provenance), "provenance leaked")
                assertEquals(0, subscriberCount(text), "text leaked")
            }
    }

    private fun HeadlessApp.captureBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }
}
