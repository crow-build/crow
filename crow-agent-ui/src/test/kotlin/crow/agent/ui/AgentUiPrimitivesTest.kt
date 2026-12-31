@file:OptIn(crow.signals.SignalInspection::class)

package crow.agent.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentEvent
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.runtime.LayoutDirection
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.ButtonBase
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless behavioral, accessibility, shimmer, and leak tests for `:crow-agent-ui` unstyled
 * primitives and `*Base` components.
 */
@RunWith(RobolectricTestRunner::class)
class AgentUiPrimitivesTest {

    @Test
    fun theReasoningTitleReadsLikeAPersonWouldSayIt() {
        val titles =
            listOf(null, 0, 1, 59, 60, 125).map { formatReasoningTitle(false, durationSeconds = it) }
        assertEquals(
            listOf("Thought", "Thought", "Thought for 1s", "Thought for 59s", "Thought for 1m", "Thought for 2m 5s"),
            titles,
        )
        assertEquals("Thinking", formatReasoningTitle(true, durationSeconds = 3))
    }

    @Test
    fun traceStateUserOverrideWinsOverAutoExpandAndAutoCollapse() {
        val state = TraceState()
        assertFalse(state.isExpanded)
        assertFalse(state.isUserOverridden)

        state.autoExpand()
        assertTrue(state.isExpanded)
        assertFalse(state.isUserOverridden)

        state.autoCollapse()
        assertFalse(state.isExpanded)

        // Manual toggle locks out automatic transitions.
        state.toggle()
        assertTrue(state.isExpanded)
        assertTrue(state.isUserOverridden)

        state.autoCollapse()
        assertTrue(state.isExpanded, "autoCollapse must not override user's open choice")

        state.collapse()
        assertFalse(state.isExpanded)
        state.autoExpand()
        assertFalse(state.isExpanded, "autoExpand must not override user's closed choice")

        state.resetUserOverride()
        assertFalse(state.isUserOverridden)
        state.autoExpand()
        assertTrue(state.isExpanded)
    }

    @Test
    fun reasoningBlockAutoOpensAutoClosesAndHonorsUserToggle() {
        var nowMs = 1_000L
        val reasoning = signal("")
        val streaming = signal(true)
        val state = TraceState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ReasoningBlockBase(
                    reasoning = reasoning.value,
                    isStreaming = streaming.value,
                    state = state,
                    clock = { nowMs },
                    chevron = { expanded -> Text(if (expanded) "CHEVRON_UP" else "CHEVRON_DOWN") },
                )
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                // Before reasoning text arrives: "Thinking", no chevron, collapsed.
                assertNotNull(app.findOrNull("Thinking"))
                assertNull(app.findOrNull("CHEVRON_UP"))
                assertNull(app.findOrNull("CHEVRON_DOWN"))
                assertFalse(state.isExpanded)

                // Reasoning tokens arrive -> auto-opens and reveals chevron + text.
                reasoning.value = "Inspecting user question..."
                app.settle()
                assertTrue(state.isExpanded)
                assertNotNull(app.findOrNull("CHEVRON_UP"))
                assertNotNull(app.findOrNull("Inspecting user question..."))

                // Answer starts after 12s -> title becomes "Thought for 12s" and auto-closes.
                nowMs += 12_000L
                streaming.value = false
                app.settle()
                assertFalse(state.isExpanded)
                assertNotNull(app.findOrNull("Thought for 12s"))
                assertNotNull(app.findOrNull("CHEVRON_DOWN"))
                assertNull(app.findOrNull("Inspecting user question..."))

                // Manual tap re-opens the completed reasoning block.
                app.tap("Thought for 12s")
                app.settle()
                assertTrue(state.isExpanded)
                assertTrue(state.isUserOverridden)
                assertNotNull(app.findOrNull("Inspecting user question..."))
            }

        // Second lifecycle: user manually toggles while streaming -> auto-close is ignored.
        val reasoning2 = signal("Step 1")
        val streaming2 = signal(true)
        val state2 = TraceState()
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ReasoningBlockBase(
                    reasoning = reasoning2.value,
                    isStreaming = streaming2.value,
                    durationSeconds = 5,
                    state = state2,
                    chevron = { expanded -> Text(if (expanded) "CHEVRON_UP" else "CHEVRON_DOWN") },
                )
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()
                assertTrue(state2.isExpanded, "auto-expanded with initial streaming text")

                // Tap to collapse, then tap again to explicitly keep open.
                app.tap("Thinking")
                app.settle()
                assertFalse(state2.isExpanded)
                assertTrue(state2.isUserOverridden)

                // More tokens arrive while streaming: stays collapsed because user closed it.
                reasoning2.value = "Step 1\nStep 2"
                app.settle()
                assertFalse(state2.isExpanded)

                // User taps to open, then answer begins: stays open because user overrode it.
                app.tap("Thinking")
                app.settle()
                assertTrue(state2.isExpanded)

                streaming2.value = false
                app.settle()
                assertNotNull(app.findOrNull("Thought for 5s"))
                assertTrue(
                    state2.isExpanded,
                    "user-opened reasoning block must stay open when answer starts",
                )
                assertNotNull(app.findOrNull("Step 1\nStep 2"))
            }
    }

    @Test
    fun traceRowShimmerRunsWhileActiveAndStopsOnCompletionOrReducedMotion() {
        val status = signal(TraceStatus.Running)
        headless(widthDp = 320, heightDp = 120, density = 1f) {
                Column(Modifier.padding(12.dp)) {
                    TraceRowBase(
                        title = "Thinking hard about Crow",
                        status = status.value,
                    )
                }
            }
            .use { app ->
                app.frames(2)
                val frameA = app.captureBitmap()
                app.frames(25)
                val frameB = app.captureBitmap()
                assertFalse(
                    frameA.sameAs(frameB),
                    "shimmer must animate glyph pixels while TraceStatus.Running",
                )

                // Reduced motion stops the shimmer immediately (settle succeeds and pixels stop changing).
                app.setReducedMotion(true)
                app.settle()
                val reducedA = app.captureBitmap()
                app.frames(25)
                val reducedB = app.captureBitmap()
                assertTrue(
                    reducedA.sameAs(reducedB),
                    "shimmer must stop when reduced motion is enabled",
                )

                // Re-enable motion, then mark completed: shimmer stops and settles cleanly.
                app.setReducedMotion(false)
                app.frames(4)
                status.value = TraceStatus.Completed
                app.settle()
                val doneA = app.captureBitmap()
                app.frames(25)
                val doneB = app.captureBitmap()
                assertTrue(
                    doneA.sameAs(doneB),
                    "shimmer must stop once TraceStatus leaves Running",
                )
            }
    }

    @Test
    fun toolCallRowDisclosesArgumentsAndResultWithStatusSemantics() {
        val status = signal(TraceStatus.Running)
        val args = signal<String?>(null)
        val result = signal<String?>(null)
        val state = TraceState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ToolCallRowBase(
                    toolName = "search_docs",
                    status = status.value,
                    description = "crow-ui",
                    arguments = args.value,
                    result = result.value,
                    state = state,
                    chevron = { expanded -> Text(if (expanded) "OPEN" else "CLOSED") },
                )
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                assertNotNull(app.findOrNull("search_docs"))
                assertNotNull(app.findOrNull("crow-ui"))
                assertNull(app.findOrNull("CLOSED"), "no chevron before arguments/result exist")
                assertTrue(allStateDescriptions(app).any { it == "Running" })

                // Arguments arrive -> chevron appears; tap expands.
                args.value = """{"query":"shimmer"}"""
                app.settle()
                assertNotNull(app.findOrNull("CLOSED"))
                assertTrue(allStateDescriptions(app).any { it == "Running, Collapsed" })

                app.tap("search_docs")
                app.settle()
                assertTrue(state.isExpanded)
                assertNotNull(app.findOrNull("""{"query":"shimmer"}"""))
                assertTrue(allStateDescriptions(app).any { it == "Running, Expanded" })

                // Tool finishes with error -> semantics update live.
                result.value = "Timeout"
                status.value = TraceStatus.Error
                app.settle()
                assertNotNull(app.findOrNull("Timeout"))
                assertTrue(allStateDescriptions(app).any { it == "Error, Expanded" })
            }
    }

    @Test
    fun taskCardBaseExpandsStepsAndUpdatesStatus() {
        val status = signal(TaskStatus.Running)
        val steps =
            signal(
                listOf(
                    TaskStep("s1", "Fetch inbox", TraceStatus.Completed, "120ms"),
                    TaskStep("s2", "Draft summary", TraceStatus.Running),
                )
            )
        val state = TraceState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                TaskCardBase(
                    title = "Morning brief",
                    status = status.value,
                    summary = "1 of 2 steps",
                    progress = 0.5f,
                    steps = steps.value,
                    state = state,
                    chevron = { expanded -> Text(if (expanded) "V" else ">") },
                )
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                assertNotNull(app.findOrNull("Morning brief"))
                assertNotNull(app.findOrNull("1 of 2 steps"))
                assertNull(app.findOrNull("Fetch inbox"))
                assertTrue(allStateDescriptions(app).any { it == "Running, Collapsed" })

                app.tap("Morning brief")
                app.settle()
                assertTrue(state.isExpanded)
                assertNotNull(app.findOrNull("Fetch inbox"))
                assertNotNull(app.findOrNull("Draft summary"))
                assertTrue(allStateDescriptions(app).any { it == "Running, Expanded" })

                status.value = TaskStatus.Completed
                steps.value =
                    listOf(
                        TaskStep("s1", "Fetch inbox", TraceStatus.Completed, "120ms"),
                        TaskStep("s2", "Draft summary", TraceStatus.Completed, "450ms"),
                    )
                app.settle()
                assertTrue(allStateDescriptions(app).any { it == "Completed, Expanded" })
            }
    }

    @Test
    fun approvalCardHandlesDisabledResolvedStatesProvenanceAndTalkBackSemantics() {
        val request =
            AgentEvent.ApprovalRequested(
                approvalId = "appr-1",
                runId = "run-1",
                callId = "call-1",
                toolName = "send_email",
                argumentsJson = """{"to":"alice@example.com"}""",
                reason = "Triggered by untrusted notification content",
                tainted = true,
                timestampMillis = 100L,
            )
        assertEquals(Provenance.Untrusted, request.provenance())

        val decision = signal(ApprovalDecision.Pending)
        val enabled = signal(false)
        var approvedCount = 0
        var deniedCount = 0
        var editCount = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ApprovalCardBase(
                    title = request.toolName,
                    actionSummary = request.reason,
                    onApprove = {
                        approvedCount++
                        decision.value = ApprovalDecision.Approved
                    },
                    onDeny = {
                        deniedCount++
                        decision.value = ApprovalDecision.Denied
                    },
                    onEdit = { editCount++ },
                    decision = decision.value,
                    provenance = request.provenance(),
                    enabled = enabled.value,
                )
            }
            .use { app ->
                app.settle()

                assertNotNull(app.findOrNull("send_email"))
                assertNotNull(app.findOrNull("Untrusted"))
                assertTrue(
                    allStateDescriptions(app).any { it == "Approval required, untrusted source" },
                    "TalkBack stateDescription must call out untrusted approval requests",
                )

                // Disabled while pending: clicks must not fire callbacks.
                app.tap("Approve")
                app.tap("Deny")
                app.tap("Edit")
                app.settle()
                assertEquals(0, approvedCount)
                assertEquals(0, deniedCount)
                assertEquals(0, editCount)

                // Enable -> Edit fires, then Approve resolves and locks all actions.
                enabled.value = true
                app.settle()
                app.tap("Edit")
                app.settle()
                assertEquals(1, editCount)

                app.tap("Approve")
                app.settle()
                assertEquals(1, approvedCount)
                assertEquals(ApprovalDecision.Approved, decision.value)
                assertTrue(allStateDescriptions(app).any { it == "Approved" })

                // Further taps after resolution are ignored.
                app.tap("Approve")
                app.tap("Deny")
                app.settle()
                assertEquals(1, approvedCount)
                assertEquals(0, deniedCount)
            }
    }

    @Test
    fun approvalCardBaseShowsGrantDurationsOnlyForCleanScopeGrant() {
        val kind = signal(ApprovalKind.ScopeGrant)
        val provenance = signal(Provenance.Trusted)
        val durations =
            signal(listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always))
        val mounted = signal(true)
        val chosen = ArrayList<GrantDuration>()
        var plainApproves = 0
        var denials = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                if (mounted.value) {
                    ApprovalCardBase(
                        title = "Allow timers?",
                        actionSummary = "Set timer for tea",
                        onApprove = { plainApproves++ },
                        onDeny = { denials++ },
                        provenance = provenance.value,
                        kind = kind.value,
                        grantDurations = durations.value,
                        onApproveWithDuration = { chosen += it },
                    )
                }
            }
            .use { app ->
                app.settle()
                // Clean ScopeGrant shows all three duration buttons + Deny.
                assertNotNull(app.findOrNull("Once"))
                assertNotNull(app.findOrNull("For this task"))
                assertNotNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Deny"))
                assertNull(app.findOrNull("Approve"))

                app.tap("Once")
                app.tap("For this task")
                app.tap("Always")
                app.settle()
                assertEquals(
                    listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always),
                    chosen,
                )

                // Tainted ScopeGrant hides For this task / Always -> falls back to Approve/Deny.
                provenance.value = Provenance.Untrusted
                app.settle()
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Approve"))
                assertNotNull(app.findOrNull("Deny"))

                // Clean AlwaysAsk hides For this task / Always even when grantDurations is populated.
                provenance.value = Provenance.Trusted
                kind.value = ApprovalKind.AlwaysAsk
                app.settle()
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Approve"))

                // PhonePoolMissing also shows only Approve / Deny (no OS grant button in R7).
                kind.value = ApprovalKind.PhonePoolMissing
                app.settle()
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNotNull(app.findOrNull("Approve"))
                app.tap("Approve")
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
    fun approvalCardBaseBiometricStatesApproveOnceOrNotAtAll() {
        val confirmation = signal(ApprovalConfirmation.Biometrics)
        val category = signal<AlwaysAskCategory?>(AlwaysAskCategory.Money)
        val mounted = signal(true)
        val chosen = ArrayList<GrantDuration>()
        var approves = 0
        var lockOpened = 0
        var denials = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                if (mounted.value) {
                    ApprovalCardBase(
                        title = "Pay 250?",
                        actionSummary = "Pays the plumber",
                        onApprove = { approves++ },
                        onDeny = { denials++ },
                        kind = ApprovalKind.ScopeGrant,
                        grantDurations = listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always),
                        onApproveWithDuration = { chosen += it },
                        confirmation = confirmation.value,
                        onSetScreenLock = { lockOpened++ },
                        alwaysAskCategory = category.value,
                    )
                }
            }
            .use { app ->
                app.settle()
                // Even a clean scope grant offers no durations when biometrics confirm it.
                assertNull(app.findOrNull("For this task"))
                assertNull(app.findOrNull("Always"))
                assertNull(app.findOrNull("Once"))
                assertNotNull(app.findOrNull("Money"))
                app.tap("Confirm with biometrics")
                app.settle()
                assertEquals(1, approves)
                assertTrue(
                    allStateDescriptions(app).any {
                        it.contains("money") && it.contains("confirm with biometrics")
                    }
                )

                category.value = AlwaysAskCategory.Credentials
                confirmation.value = ApprovalConfirmation.ScreenLock
                app.settle()
                assertNotNull(app.findOrNull("Credentials"))
                assertNull(app.findOrNull("Confirm with biometrics"))
                app.tap("Confirm with screen lock")
                app.settle()
                assertEquals(2, approves)

                // No screen lock: approving is impossible; the card offers the settings and Deny.
                confirmation.value = ApprovalConfirmation.NoScreenLock
                app.settle()
                assertNull(app.findOrNull("Confirm with screen lock"))
                assertNull(app.findOrNull("Approve"))
                app.tap("Set a screen lock")
                app.tap("Deny")
                app.settle()
                assertEquals(2, approves)
                assertEquals(1, lockOpened)
                assertEquals(1, denials)
                assertTrue(allStateDescriptions(app).any { it.contains("needs a screen lock") })

                // Back to a tap: the durations return.
                category.value = null
                confirmation.value = ApprovalConfirmation.Tap
                app.settle()
                app.tap("For this task")
                app.settle()
                assertEquals(listOf(GrantDuration.ForThisTask), chosen)

                mounted.value = false
                app.settle()
                assertEquals(0, subscriberCount(confirmation))
                assertEquals(0, subscriberCount(category))
            }
    }

    @Test
    fun approvalActionsRefuseApprovalWithoutAScreenLockAndClampDurations() {
        val confirmation = signal(ApprovalConfirmation.NoScreenLock)
        var captured: ApprovalActions? = null
        val chosen = ArrayList<GrantDuration>()
        var approves = 0
        var lockOpened = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ApprovalCardBase(
                    title = "Pay?",
                    actionSummary = "Pays",
                    onApprove = { approves++ },
                    onDeny = {},
                    kind = ApprovalKind.ScopeGrant,
                    grantDurations = listOf(GrantDuration.Once, GrantDuration.Always),
                    onApproveWithDuration = { chosen += it },
                    confirmation = confirmation.value,
                    onSetScreenLock = { lockOpened++ },
                    actionsSlot = { _, _, actions -> captured = actions },
                )
            }
            .use { app ->
                app.settle()
                val actions = assertNotNull(captured)
                actions.approve()
                actions.approveWithDuration(GrantDuration.Always)
                assertEquals(0, approves)
                assertTrue(chosen.isEmpty())
                assertNotNull(actions.setScreenLock).invoke()
                assertEquals(1, lockOpened)

                confirmation.value = ApprovalConfirmation.Biometrics
                app.settle()
                actions.approveWithDuration(GrantDuration.Always)
                assertEquals(listOf(GrantDuration.Once), chosen, "a biometric approval is Once only")
                assertNotNull(actions.setScreenLock).invoke()
                assertEquals(1, lockOpened, "the settings link is for the no-lock state only")
            }
    }

    @Test
    fun messageStatusTransitionsAndRetryActionSemantics() {
        val status = signal(MessageStatus.Sending)
        val detail = signal<String?>(null)
        var retries = 0

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                MessageBase(
                    role = MessageRole.User,
                    status = status.value,
                    statusSlot = { s ->
                        MessageStatusBadgeBase(
                            status = s,
                            detail = detail.value,
                            onRetry = { retries++ },
                        ) { cur, det ->
                            Text(cur.defaultAccessibilityLabel(det))
                        }
                    },
                ) {
                    Text("Hello Raven")
                }
            }
            .use { app ->
                app.settle()
                val expected =
                    listOf(
                        MessageStatus.Sending to "Sending",
                        MessageStatus.Sent to "Sent",
                        MessageStatus.WaitingForNetwork to "Waiting for network",
                        MessageStatus.Seen to "Seen",
                        MessageStatus.Working to "Working",
                        MessageStatus.Failed to "Failed",
                        MessageStatus.Stopped to "Stopped",
                    )
                for ((st, label) in expected) {
                    status.value = st
                    app.settle()
                    assertNotNull(app.findOrNull(label), "Status text for $st must render")
                    assertTrue(
                        allStateDescriptions(app).any { it == label },
                        "TalkBack stateDescription must match '$label' for $st",
                    )
                }

                // Detail suffix while Working.
                status.value = MessageStatus.Working
                detail.value = "Running tool"
                app.settle()
                assertTrue(allStateDescriptions(app).any { it == "Working: Running tool" })

                // Failed state exposes semantic Retry action.
                detail.value = null
                status.value = MessageStatus.Failed
                app.settle()
                val retryNode = findNodeWithAction(app, "Retry")
                assertNotNull(retryNode, "Failed status must advertise Retry semantic action")
                val actionId =
                    retryNode.actionList.first { it.label?.toString() == "Retry" }.id
                assertTrue(
                    app.host.accessibilityNodeProvider.performAction(
                        retryNode.virtualId,
                        actionId,
                        null,
                    )
                )
                assertEquals(1, retries)

                // Once no longer Failed, Retry action disappears.
                status.value = MessageStatus.Sent
                app.settle()
                assertNull(findNodeWithAction(app, "Retry"))
            }
    }

    @Test
    fun zeroReactiveLeaksWhenUnmountingAllAgentUiComponents() {
        val mounted = signal(true)
        val msgStatus = signal(MessageStatus.Working)
        val traceTitle = signal("Searching")
        val traceStatus = signal(TraceStatus.Running)
        val reasoning = signal("Reasoning step")
        val reasoningStreaming = signal(true)
        val toolArgs = signal<String?>("""{"q":"crow"}""")
        val toolResult = signal<String?>("ok")
        val taskStatus = signal(TaskStatus.Running)
        val taskSteps = signal(listOf(TaskStep("1", "Step 1", TraceStatus.Running)))
        val approvalDecision = signal(ApprovalDecision.Pending)
        val approvalProvenance = signal(Provenance.Untrusted)

        headless(widthDp = 400, heightDp = 900, density = 1f) {
                if (mounted.value) {
                    Column {
                        MessageBase(
                            role = MessageRole.Assistant,
                            status = msgStatus.value,
                            header = {
                                TraceRowBase(
                                    title = traceTitle.value,
                                    status = traceStatus.value,
                                    hasDetails = true,
                                    details = { Text("detail") },
                                )
                                ReasoningBlockBase(
                                    reasoning = reasoning.value,
                                    isStreaming = reasoningStreaming.value,
                                )
                                ToolCallRowBase(
                                    toolName = "search",
                                    status = traceStatus.value,
                                    arguments = toolArgs.value,
                                    result = toolResult.value,
                                )
                            },
                            statusSlot = { s ->
                                MessageStatusBadgeBase(status = s) { cur, _ -> Text(cur.name) }
                            },
                        ) {
                            Text("Answer")
                            TaskCardBase(
                                title = "Job",
                                status = taskStatus.value,
                                steps = taskSteps.value,
                            )
                            ApprovalCardBase(
                                title = "Approve action",
                                actionSummary = "Send message",
                                onApprove = {},
                                onDeny = {},
                                decision = approvalDecision.value,
                                provenance = approvalProvenance.value,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                mounted.value = false
                app.settle()

                assertEquals(0, subscriberCount(msgStatus), "msgStatus leaked")
                assertEquals(0, subscriberCount(traceTitle), "traceTitle leaked")
                assertEquals(0, subscriberCount(traceStatus), "traceStatus leaked")
                assertEquals(0, subscriberCount(reasoning), "reasoning leaked")
                assertEquals(0, subscriberCount(reasoningStreaming), "reasoningStreaming leaked")
                assertEquals(0, subscriberCount(toolArgs), "toolArgs leaked")
                assertEquals(0, subscriberCount(toolResult), "toolResult leaked")
                assertEquals(0, subscriberCount(taskStatus), "taskStatus leaked")
                assertEquals(0, subscriberCount(taskSteps), "taskSteps leaked")
                assertEquals(0, subscriberCount(approvalDecision), "approvalDecision leaked")
                assertEquals(0, subscriberCount(approvalProvenance), "approvalProvenance leaked")
            }
    }

    @Test
    fun reasoningBlockSecondStreamingCycleResetsDurationTimer() {
        var nowMs = 1_000L
        val reasoning = signal("First thought")
        val streaming = signal(true)

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                ReasoningBlockBase(
                    reasoning = reasoning.value,
                    isStreaming = streaming.value,
                    clock = { nowMs },
                )
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()
                assertNotNull(app.findOrNull("Thinking"))

                // Cycle 1: 5 seconds.
                nowMs += 5_000L
                streaming.value = false
                app.settle()
                assertNotNull(app.findOrNull("Thought for 5s"))

                // Idle gap of 20 seconds before cycle 2 starts.
                nowMs += 20_000L
                streaming.value = true
                reasoning.value = "Second thought"
                app.settle()
                assertNotNull(app.findOrNull("Thinking"))

                // Cycle 2: 3 seconds (must NOT measure 28s from cycle 1's start!).
                nowMs += 3_000L
                streaming.value = false
                app.settle()
                assertNotNull(
                    app.findOrNull("Thought for 3s"),
                    "second streaming cycle must measure from cycle 2 start, not cycle 1",
                )
            }
    }

    @Test
    fun nonExpandableHeadersExposeNoClickActionAndExpandableExecutesA11yExpandCollapse() {
        val traceHasDetails = signal(false)
        val traceState = TraceState()
        val taskSteps = signal<List<TaskStep>>(emptyList())
        val taskState = TraceState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Column(Modifier.padding(12.dp)) {
                    TraceRowBase(
                        title = "TraceHeader",
                        status = TraceStatus.Running,
                        hasDetails = traceHasDetails.value,
                        state = traceState,
                        chevron = { Text("CHEV") },
                        details = { Text("TraceDetailBody") },
                    )
                    TaskCardBase(
                        title = "TaskHeader",
                        status = TaskStatus.Running,
                        steps = taskSteps.value,
                        state = taskState,
                        chevron = { Text("TCHEV") },
                    )
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                app.settle()

                // Non-expandable headers must NOT advertise ACTION_CLICK or expand/collapse.
                val clickableNodesBefore = mutableListOf<AccessibilityNodeInfo>()
                walkA11y(app) { _, info ->
                    val hasClickAction =
                        info.actionList.any {
                            it.id == AccessibilityNodeInfo.ACTION_CLICK ||
                                it.id == AccessibilityNodeInfo.ACTION_EXPAND ||
                                it.id == AccessibilityNodeInfo.ACTION_COLLAPSE
                        }
                    if (info.isClickable || hasClickAction) clickableNodesBefore += info
                }
                assertTrue(
                    clickableNodesBefore.isEmpty(),
                    "non-expandable TraceRowBase/TaskCardBase must expose no clickable/expand actions",
                )

                // Become expandable -> execute TalkBack ACTION_EXPAND and ACTION_COLLAPSE directly.
                traceHasDetails.value = true
                taskSteps.value = listOf(TaskStep("1", "StepAlpha", TraceStatus.Completed))
                app.settle()

                val expandNodes = findAllNodesWithActionId(app, AccessibilityNodeInfo.ACTION_EXPAND)
                assertEquals(2, expandNodes.size, "both TraceRowBase and TaskCardBase expose ACTION_EXPAND")

                // Expand both via accessibility provider.
                for (node in expandNodes) {
                    assertTrue(
                        app.host.accessibilityNodeProvider.performAction(
                            node.virtualId,
                            AccessibilityNodeInfo.ACTION_EXPAND,
                            null,
                        )
                    )
                }
                app.settle()
                assertTrue(traceState.isExpanded)
                assertTrue(taskState.isExpanded)
                assertNotNull(app.findOrNull("TraceDetailBody"))
                assertNotNull(app.findOrNull("StepAlpha"))

                // Collapse both via ACTION_COLLAPSE.
                val collapseNodes =
                    findAllNodesWithActionId(app, AccessibilityNodeInfo.ACTION_COLLAPSE)
                assertEquals(
                    2,
                    collapseNodes.size,
                    "both expanded TraceRowBase and TaskCardBase expose ACTION_COLLAPSE",
                )
                for (node in collapseNodes) {
                    assertTrue(
                        app.host.accessibilityNodeProvider.performAction(
                            node.virtualId,
                            AccessibilityNodeInfo.ACTION_COLLAPSE,
                            null,
                        )
                    )
                }
                app.settle()
                assertFalse(traceState.isExpanded)
                assertFalse(taskState.isExpanded)
                assertNull(app.findOrNull("TraceDetailBody"))
                assertNull(app.findOrNull("StepAlpha"))
            }
    }

    @Test
    fun messageBaseExposesSpeakerRoleSemanticsWithoutMergingChildButtons() {
        var clicked = 0
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Column {
                    MessageBase(role = MessageRole.User) { Text("Hi") }
                    MessageBase(
                        role = MessageRole.Assistant,
                        actions = { ButtonBase(onClick = { clicked++ }) { Text("CopyBtn") } },
                    ) {
                        Text("Hello")
                    }
                    MessageBase(role = MessageRole.System) { Text("Connected") }
                }
            }
            .use { app ->
                app.settle()
                val descriptions = mutableListOf<String>()
                walkA11y(app) { _, info ->
                    info.contentDescription?.toString()?.let(descriptions::add)
                }
                assertTrue("User message" in descriptions)
                assertTrue("Assistant message" in descriptions)
                assertTrue("System message" in descriptions)

                // Child button remains independently tappable.
                app.tap("CopyBtn")
                app.settle()
                assertEquals(1, clicked)
            }
    }

    @Test
    fun traceRowShimmerRunsInRtlAndLongTitleKeepsChevronOnScreen() {
        val status = signal(TraceStatus.Running)
        headless(
                widthDp = 240,
                heightDp = 160,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Column(Modifier.padding(8.dp)) {
                    TraceRowBase(
                        title =
                            "A very long running tool title that must ellipsize cleanly without pushing the chevron off screen",
                        status = status.value,
                        hasDetails = true,
                        chevron = { Text("CHEV") },
                        details = { Text("Details") },
                    )
                }
            }
            .use { app ->
                app.frames(2)
                val rtlFrameA = app.captureBitmap()
                val chevBounds = app.find("CHEV")
                assertTrue(
                    chevBounds.left >= 0f && chevBounds.right <= 240f,
                    "chevron must stay inside viewport bounds (bounds=$chevBounds)",
                )

                app.frames(25)
                val rtlFrameB = app.captureBitmap()
                assertFalse(
                    rtlFrameA.sameAs(rtlFrameB),
                    "shimmer must animate in RTL while TraceStatus.Running",
                )

                status.value = TraceStatus.Completed
                app.settle()
                val doneA = app.captureBitmap()
                app.frames(20)
                val doneB = app.captureBitmap()
                assertTrue(doneA.sameAs(doneB), "RTL shimmer must stop when completed")
            }
    }

    @Test
    fun approvalCardBasePhonePoolMissingShowsOsGrantButtonAndHidesDurations() {
        val kind = signal(ApprovalKind.PhonePoolMissing)
        val grantLabel = signal("Grant permission")
        val decision = signal(ApprovalDecision.Pending)
        var grantClicks = 0
        var approveClicks = 0
        var denyClicks = 0

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                ApprovalCardBase(
                    title = "Check your location?",
                    actionSummary = "Reads your approximate location.",
                    onApprove = { approveClicks++ },
                    onDeny = {
                        denyClicks++
                        decision.value = ApprovalDecision.Denied
                    },
                    decision = decision.value,
                    kind = kind.value,
                    grantDurations = listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always),
                    onGrantOsPermission = { grantClicks++ },
                    grantOsPermissionLabel = grantLabel.value,
                )
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Grant permission"))
                assertNotNull(app.findOrNull("Deny"))
                assertNull(app.findOrNull("Approve"))
                assertNull(app.findOrNull("Once"))
                assertNull(app.findOrNull("Always"))
                assertTrue(allStateDescriptions(app).any { "device permission required" in it })

                app.tap("Grant permission")
                app.settle()
                assertEquals(1, grantClicks)
                assertEquals(0, approveClicks)

                // Live transition to permanently denied updates button label in place.
                grantLabel.value = "Open app settings"
                app.settle()
                assertNotNull(app.findOrNull("Open app settings"))
                app.tap("Open app settings")
                app.settle()
                assertEquals(2, grantClicks)

                // Transitioning to ScopeGrant reveals grantDurations and hides OS grant label.
                kind.value = ApprovalKind.ScopeGrant
                app.settle()
                assertNull(app.findOrNull("Open app settings"))
                assertNotNull(app.findOrNull("Once"))
                assertNotNull(app.findOrNull("For this task"))
                assertNotNull(app.findOrNull("Always"))

                // Back to PhonePoolMissing, Deny still works and locks the card.
                kind.value = ApprovalKind.PhonePoolMissing
                app.settle()
                app.tap("Deny")
                app.settle()
                assertEquals(1, denyClicks)
                assertEquals(ApprovalDecision.Denied, decision.value)
            }

        assertEquals(0, subscriberCount(kind))
        assertEquals(0, subscriberCount(grantLabel))
        assertEquals(0, subscriberCount(decision))
    }

    private fun findAllNodesWithActionId(app: HeadlessApp, actionId: Int): List<VirtualNode> {
        val out = ArrayList<VirtualNode>()
        walkA11y(app) { id, info ->
            if (info.actionList.any { it.id == actionId }) {
                out += VirtualNode(id, info)
            }
        }
        return out
    }

    private fun HeadlessApp.captureBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    private data class VirtualNode(val virtualId: Int, val info: AccessibilityNodeInfo) {
        val actionList: List<AccessibilityNodeInfo.AccessibilityAction>
            get() = info.actionList
    }

    private fun walkA11y(app: HeadlessApp, visit: (Int, AccessibilityNodeInfo) -> Unit) {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun dfs(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                visit(virtualId, info)
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) dfs(childId)
            }
        }
        dfs(AccessibilityNodeProvider.HOST_VIEW_ID)
    }

    private fun allStateDescriptions(app: HeadlessApp): List<String> {
        val out = ArrayList<String>()
        walkA11y(app) { _, info -> info.stateDescription?.toString()?.let(out::add) }
        return out
    }

    private fun findNodeWithAction(app: HeadlessApp, label: String): VirtualNode? {
        var found: VirtualNode? = null
        walkA11y(app) { id, info ->
            if (found == null && info.actionList.any { it.label?.toString() == label }) {
                found = VirtualNode(id, info)
            }
        }
        return found
    }
}
