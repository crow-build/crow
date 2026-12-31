@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens.agent

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.agent.ui.ApprovalConfirmation
import crow.agent.ui.ApprovalDecision
import crow.agent.ui.MessageRole
import crow.agent.ui.MessageStatus
import crow.agent.ui.TaskStatus
import crow.agent.ui.TaskStep
import crow.agent.ui.TraceState
import crow.agent.ui.TraceStatus
import crow.lens.LensTheme
import crow.runtime.LayoutDirection
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * Headless UI, dark-theme, shimmer, accessibility, and reactive-leak tests for `:crow-lens-agent`.
 */
@RunWith(RobolectricTestRunner::class)
class LensAgentComponentsTest {

    @Test
    fun aRepliesFirstActionIconLinesUpWithItsText() {
        for (direction in LayoutDirection.entries) {
            headless(widthDp = 300, heightDp = 300, density = 1f, layoutDirection = direction) {
                    LensTheme {
                        AgentMessage(role = MessageRole.Assistant, onCopy = {}) { Text("Reply") }
                    }
                }
                .use { app ->
                    app.settle()
                    // A 32 dp button around an 18 dp icon: 7 dp of it hang outside the column.
                    val copy = app.find("Copy")
                    if (direction == LayoutDirection.Ltr) assertEquals(-7f, copy.left)
                    else assertEquals(307f, copy.right)
                }
        }
    }

    /** Pictures sit above the words, and a message of only pictures has no empty bubble under them. */
    @Test
    fun aPersonsAttachmentsSitAboveTheirBubbleWhichCanBeLeftOut() {
        val bubble = signal(true)
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                LensTheme {
                    AgentMessage(
                        role = MessageRole.User,
                        attachments = { Text("Picture") },
                        showUserBubble = bubble.value,
                    ) {
                        Text("Words")
                    }
                }
            }
            .use { app ->
                app.settle()
                val picture = app.find("Picture")
                val words = app.find("Words")
                assertTrue(picture.bottom <= words.top, "$picture above $words")
                assertTrue(picture.right > 200f, "on the person's side: $picture")

                bubble.value = false
                app.settle()
                assertNotNull(app.findOrNull("Picture"))
                assertNull(app.findOrNull("Words"))
            }
    }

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
                assertNotNull(app.findOrNull("Outside content"))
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
    fun lensApprovalCardShowsGrantDurationsOnlyForCleanScopeGrant() {
        val kind = signal(ApprovalKind.ScopeGrant)
        val provenance = signal(Provenance.Trusted)
        val durations =
            signal(listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always))
        val mounted = signal(true)
        val picked = ArrayList<GrantDuration>()
        var plainApproves = 0
        var denials = 0

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme(dark = true) {
                    if (mounted.value) {
                        Column(Modifier.padding(16.dp)) {
                            ApprovalCard(
                                title = "Set timer “Tea”?",
                                actionSummary = "Steep tea in 5 minutes",
                                onApprove = { plainApproves++ },
                                onDeny = { denials++ },
                                provenance = provenance.value,
                                approveLabel = "Allow",
                                kind = kind.value,
                                grantDurations = durations.value,
                                onApproveWithDuration = { picked += it },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Once"))
                assertNotNull(app.findOrNull("For this task"))
                assertNotNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Deny"))
                assertNull(app.findOrNull("Allow"))

                app.tap("For this task")
                app.tap("Always")
                app.settle()
                assertEquals(listOf(GrantDuration.ForThisTask, GrantDuration.Always), picked)

                // Tainted hides duration choices.
                provenance.value = Provenance.Untrusted
                app.settle()
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Allow"))
                assertNotNull(app.findOrNull("Deny"))

                // AlwaysAsk hides duration choices even when clean.
                provenance.value = Provenance.Trusted
                kind.value = ApprovalKind.AlwaysAsk
                app.settle()
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Allow"))

                app.tap("Allow")
                app.tap("Deny")
                app.settle()
                assertEquals(1, plainApproves)
                assertEquals(1, denials)

                mounted.value = false
                app.settle()
                assertEquals(0, subscriberCount(kind))
                assertEquals(0, subscriberCount(provenance))
                assertEquals(0, subscriberCount(durations))
            }
    }

    @Test
    fun lensApprovalCardBiometricsScreenLockNoLockAndAlwaysAskCategoryWithZeroLeaks() {
        val confirmation = signal(ApprovalConfirmation.Biometrics)
        val category = signal<AlwaysAskCategory?>(AlwaysAskCategory.Money)
        val provenance = signal(Provenance.Trusted)
        val decision = signal(ApprovalDecision.Pending)
        val mounted = signal(true)
        var approves = 0
        var denials = 0
        var lockOpened = 0

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme(dark = true) {
                    if (mounted.value) {
                        Column(Modifier.padding(16.dp)) {
                            ApprovalCard(
                                title = "Send payment?",
                                actionSummary = "Pay $24.00 to Acme Coffee",
                                onApprove = { approves++ },
                                onDeny = { denials++ },
                                decision = decision.value,
                                provenance = provenance.value,
                                approveLabel = "Allow",
                                kind = ApprovalKind.ScopeGrant,
                                grantDurations =
                                    listOf(
                                        GrantDuration.Once,
                                        GrantDuration.ForThisTask,
                                        GrantDuration.Always,
                                    ),
                                confirmation = confirmation.value,
                                alwaysAskCategory = category.value,
                                onSetScreenLock = { lockOpened++ },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Biometrics hides grant durations and Allow, shows Money badge and biometric CTA.
                assertNotNull(app.findOrNull("Money"))
                assertNotNull(app.findOrNull("Confirm with biometrics"))
                assertNotNull(app.findOrNull("Deny"))
                assertNull(app.findOrNull("Allow"))
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))

                app.tap("Confirm with biometrics")
                app.settle()
                assertEquals(1, approves)

                // Screen lock mode + tainted shows both category and Outside content badges.
                provenance.value = Provenance.Untrusted
                category.value = AlwaysAskCategory.ActingAsPerson
                confirmation.value = ApprovalConfirmation.ScreenLock
                app.settle()
                assertNotNull(app.findOrNull("Acts as you"))
                assertNotNull(app.findOrNull("Outside content"))
                assertNotNull(app.findOrNull("Confirm with screen lock"))
                app.tap("Confirm with screen lock")
                app.settle()
                assertEquals(2, approves)

                // No screen lock refuses approval, explains how to fix it, and opens settings.
                category.value = AlwaysAskCategory.Credentials
                confirmation.value = ApprovalConfirmation.NoScreenLock
                app.settle()
                assertNotNull(app.findOrNull("Credentials"))
                assertNotNull(
                    app.findOrNull("Set a screen lock in Android Settings to confirm this action.")
                )
                assertNotNull(app.findOrNull("Set a screen lock"))
                assertNull(app.findOrNull("Confirm with biometrics"))
                assertNull(app.findOrNull("Confirm with screen lock"))
                assertNull(app.findOrNull("Allow"))

                app.tap("Set a screen lock")
                app.tap("Deny")
                app.settle()
                assertEquals(2, approves)
                assertEquals(1, lockOpened)
                assertEquals(1, denials)

                // Resolved state hides notice and actions while preserving badges.
                decision.value = ApprovalDecision.Denied
                app.settle()
                assertNotNull(app.findOrNull("Denied"))
                assertNotNull(app.findOrNull("Credentials"))
                assertNotNull(app.findOrNull("Outside content"))
                assertNull(app.findOrNull("Set a screen lock"))
                assertNull(
                    app.findOrNull("Set a screen lock in Android Settings to confirm this action.")
                )

                mounted.value = false
                app.settle()
                assertEquals(0, subscriberCount(confirmation))
                assertEquals(0, subscriberCount(category))
                assertEquals(0, subscriberCount(provenance))
                assertEquals(0, subscriberCount(decision))
            }
    }

    @Test
    fun approvalAnswersShareTheCardsWidthAndStackWhenTheLabelIsLong() {
        val confirmation = signal(ApprovalConfirmation.Tap)
        headless(widthDp = 360, heightDp = 600, density = 1f) {
                LensTheme {
                    ApprovalCard(
                        title = "Send payment",
                        actionSummary = "Pay $24.00 to Acme Coffee",
                        onApprove = {},
                        onDeny = {},
                        provenance = Provenance.Untrusted,
                        confirmation = confirmation.value,
                        approveLabel = "Allow",
                    )
                }
            }
            .use { app ->
                app.settle()
                val deny = app.find("Deny")
                val allow = app.find("Allow")
                assertEquals(deny.top, allow.top, "the two answers share a line")
                assertTrue(deny.right < 180f && allow.left > 180f, "half the card each, yes last: $deny $allow")
                assertTrue(app.find("Outside content").top >= app.find("Send payment").bottom)

                confirmation.value = ApprovalConfirmation.Biometrics
                app.settle()
                val confirm = app.find("Confirm with biometrics")
                assertTrue(app.find("Deny").top >= confirm.bottom, "a long label gets the whole width")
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

    @Test
    fun copyActionButtonAutoResetsAfterTwoSecondsExtendsOnDoubleTapAndCancelsOnUnmount() {
        val mounted = signal(true)
        var copyCount = 0

        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme {
                    if (mounted.value) {
                        Column(Modifier.padding(16.dp)) {
                            CopyActionButton(onCopy = { copyCount++ })
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Copy"))

                // First tap: turns into "Copied".
                app.tap("Copy")
                app.settle()
                assertEquals(1, copyCount)
                assertNotNull(app.findOrNull("Copied"))

                // Advance 1.5s -> still "Copied".
                ShadowLooper.idleMainLooper(1_500L, TimeUnit.MILLISECONDS)
                app.settle()
                assertNotNull(app.findOrNull("Copied"))

                // Rapid second tap at 1.5s extends the 2s timer.
                app.tap("Copied")
                app.settle()
                assertEquals(2, copyCount)
                assertNotNull(app.findOrNull("Copied"))

                // Advance another 1.5s (3.0s since tap 1, 1.5s since tap 2) -> STILL "Copied".
                ShadowLooper.idleMainLooper(1_500L, TimeUnit.MILLISECONDS)
                app.settle()
                assertNotNull(
                    app.findOrNull("Copied"),
                    "rapid second tap must reset the 2s feedback timer",
                )

                // Advance final 600ms (2.1s since tap 2) -> resets to "Copy".
                ShadowLooper.idleMainLooper(600L, TimeUnit.MILLISECONDS)
                app.settle()
                assertNotNull(app.findOrNull("Copy"))
                assertNull(app.findOrNull("Copied"))

                // Unmount while a fresh 2s timer is pending -> timer cancels cleanly without error.
                app.tap("Copy")
                app.settle()
                assertNotNull(app.findOrNull("Copied"))
                mounted.value = false
                app.settle()
                ShadowLooper.idleMainLooper(3_000L, TimeUnit.MILLISECONDS)
                app.settle()
                assertEquals(3, copyCount)
            }
    }

    @Test
    fun agentMessageMirrorsHorizontallyInRtl() {
        headless(
                widthDp = 400,
                heightDp = 400,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme(dark = true) {
                    Column(Modifier.padding(16.dp)) {
                        AgentMessage(role = MessageRole.User) { Text("RTL User") }
                        AgentMessage(role = MessageRole.Assistant) { Text("RTL Assistant") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val userBounds = app.find("RTL User")
                val assistantBounds = app.find("RTL Assistant")
                assertTrue(
                    userBounds.left < 60f,
                    "RTL user bubble must align to the visual left edge (bounds=$userBounds)",
                )
                assertTrue(
                    assistantBounds.right > 320f,
                    "RTL assistant message must align to the visual right edge (bounds=$assistantBounds)",
                )
            }
    }

    @Test
    fun agentMessageTextForwardsModifierToCustomRenderer() {
        headless(widthDp = 320, heightDp = 160, density = 1f) {
                LensTheme {
                    AgentMessageText(
                        text = "Body",
                        modifier = Modifier.padding(start = 32.dp, top = 20.dp),
                        renderer = { raw, _ -> Text("CUSTOM:$raw") },
                    )
                }
            }
            .use { app ->
                app.settle()
                val bounds = app.find("CUSTOM:Body")
                assertTrue(
                    bounds.left >= 31f && bounds.top >= 19f,
                    "AgentMessageText must apply modifier to custom renderer (bounds=$bounds)",
                )
            }
    }

    @Test
    fun traceRowDetailRailSpansFullContentHeightAndMirrorsInRtl() {
        fun checkRail(dir: LayoutDirection) {
            val state = TraceState(initialExpanded = true)
            headless(widthDp = 320, heightDp = 300, density = 1f, layoutDirection = dir) {
                    LensTheme(dark = false) {
                        Column(Modifier.padding(16.dp)) {
                            TraceRow(
                                title = "Search",
                                status = TraceStatus.Completed,
                                hasDetails = true,
                                state = state,
                                details = {
                                    Text("Line 1\nLine 2\nLine 3\nLine 4\nLine 5\nLine 6")
                                },
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val bmp = app.captureBitmap()
                    val detailBounds = app.find("Line 1\nLine 2\nLine 3\nLine 4\nLine 5\nLine 6")
                    assertTrue(
                        detailBounds.height > 60f,
                        "multi-line detail should be > 60px tall (height=${detailBounds.height})",
                    )
                    // In light mode Lens.colors.border is 0xFFE4E4E7 (gray hairline on white/transparent).
                    val railX =
                        if (dir == LayoutDirection.Ltr) {
                            (16 + 7 + 1).coerceIn(0, bmp.width - 1)
                        } else {
                            (320 - 16 - 7 - 1).coerceIn(0, bmp.width - 1)
                        }
                    val topY = (detailBounds.top.toInt() + 4).coerceIn(0, bmp.height - 1)
                    val bottomY = (detailBounds.bottom.toInt() - 4).coerceIn(0, bmp.height - 1)
                    val topPx = bmp.getPixel(railX, topY)
                    val bottomPx = bmp.getPixel(railX, bottomY)
                    assertTrue(
                        Color.alpha(topPx) > 200 && Color.alpha(bottomPx) > 200,
                        "rail must draw at both top ($topY) and bottom ($bottomY) of details in $dir",
                    )
                }
        }
        checkRail(LayoutDirection.Ltr)
        checkRail(LayoutDirection.Rtl)
    }

    @Test
    fun agentMessageUserBubbleExposesToggleSemanticsOnlyWhenActionsExist() {
        headless(widthDp = 360, heightDp = 400, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        AgentMessage(role = MessageRole.User) { Text("Static user bubble") }
                        AgentMessage(
                            role = MessageRole.User,
                            onCopy = {},
                            showUserActionsOnTap = true,
                        ) {
                            Text("Interactive user bubble")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val getChildId =
                    AccessibilityNodeInfo::class.java.getMethod(
                        "getChildId",
                        Int::class.javaPrimitiveType,
                    )
                var staticClickable = false
                var interactiveHasExpand = false
                fun walk(vid: Int) {
                    val info = provider.createAccessibilityNodeInfo(vid) ?: return
                    val text =
                        listOfNotNull(info.text, info.contentDescription).joinToString(" ")
                    if ("Static user bubble" in text && info.isClickable) {
                        staticClickable = true
                    }
                    if (
                        "Interactive user bubble" in text &&
                            info.actionList.any {
                                it.id == AccessibilityNodeInfo.ACTION_EXPAND
                            }
                    ) {
                        interactiveHasExpand = true
                    }
                    for (i in 0 until info.childCount) {
                        val child = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                        if (child != AccessibilityNodeProvider.HOST_VIEW_ID) walk(child)
                    }
                }
                walk(AccessibilityNodeProvider.HOST_VIEW_ID)
                assertFalse(
                    staticClickable,
                    "user bubble with no actions must not advertise click semantics",
                )
                assertTrue(
                    interactiveHasExpand,
                    "interactive user bubble must expose expand toggle semantics",
                )
            }
    }

    @Test
    fun agentMarkdownStreamsIncrementallyAndFollowsLensThemeWithZeroLeaks() {
        val text = signal("# Hello")
        val streaming = signal(true)
        val dark = signal(false)

        headless(widthDp = 360, heightDp = 320, density = 1f) {
                LensTheme(dark = dark.value) {
                    AgentMarkdown(
                        text = text.value,
                        isStreaming = streaming.value,
                    )
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Hello"))

                text.value = "# Hello\n\n```kotlin\nval answer = 42\n```\n"
                app.settle()
                assertNotNull(app.findOrNull("val answer = 42"))

                streaming.value = false
                app.settle()
                assertNotNull(app.findOrNull("Hello"))
                assertNotNull(app.findOrNull("val answer = 42"))

                dark.value = true
                app.settle()
                assertNotNull(app.findOrNull("Hello"))
                assertNotNull(app.findOrNull("val answer = 42"))
            }

        assertEquals(0, subscriberCount(text))
        assertEquals(0, subscriberCount(streaming))
        assertEquals(0, subscriberCount(dark))
    }

    @Test
    fun lensApprovalCardPhonePoolMissingShowsOsGrantButtonAndTransitionsToScopeGrant() {
        val kind = signal(ApprovalKind.PhonePoolMissing)
        val label = signal("Grant permission")
        var grantClicks = 0
        var approveClicks = 0
        var denyClicks = 0

        headless(widthDp = 400, heightDp = 500, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        ApprovalCard(
                            title = "Check your location?",
                            actionSummary = "Reads your approximate location.",
                            onApprove = { approveClicks++ },
                            onDeny = { denyClicks++ },
                            kind = kind.value,
                            grantDurations =
                                listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always),
                            onGrantOsPermission = { grantClicks++ },
                            grantOsPermissionLabel = label.value,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Grant permission"))
                assertNotNull(app.findOrNull("Deny"))
                assertNull(app.findOrNull("Approve"))
                assertNull(app.findOrNull("Once"))

                app.tap("Grant permission")
                app.settle()
                assertEquals(1, grantClicks)
                assertEquals(0, approveClicks)

                label.value = "Open app settings"
                app.settle()
                assertNotNull(app.findOrNull("Open app settings"))
                app.tap("Open app settings")
                app.settle()
                assertEquals(2, grantClicks)

                kind.value = ApprovalKind.ScopeGrant
                app.settle()
                assertNull(app.findOrNull("Open app settings"))
                assertNotNull(app.findOrNull("Once"))
                assertNotNull(app.findOrNull("For this task"))
                assertNotNull(app.findOrNull("Always"))

                app.tap("Deny")
                app.settle()
                assertEquals(1, denyClicks)
            }

        assertEquals(0, subscriberCount(kind))
        assertEquals(0, subscriberCount(label))
    }

    private fun HeadlessApp.captureBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }
}
