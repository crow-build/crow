package crow.raven.conversation

import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.agent.ui.ApprovalConfirmation
import crow.agent.ui.MessageRole as AgentMessageRole
import crow.agent.ui.MessageStatus as AgentMessageStatus
import crow.agent.ui.TraceStatus
import crow.color.withAlpha
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.agent.AgentActionButton
import crow.lens.agent.AgentMarkdown
import crow.lens.agent.AgentMessage
import crow.lens.agent.ApprovalCard
import crow.lens.agent.LensGenUiCards
import crow.lens.agent.MessageStatusIndicator
import crow.lens.agent.ReasoningBlock
import crow.lens.agent.TraceRow
import crow.markdown.MarkdownCallbacks
import crow.markdown.MarkdownComponents
import crow.markdown.RemoteImagePolicy
import crow.raven.data.ChatErrorKind
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplySource
import crow.raven.data.StepState
import crow.raven.safety.PhonePermissions
import crow.runtime.For
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.symbols.Symbols
import crow.symbols.rounded.Error
import crow.symbols.rounded.ReceiptLong
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.Schedule
import crow.symbols.rounded.Send
import crow.system.BiometricAvailability
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.Row
import crow.ui.SelectionContainer
import crow.ui.SelectionContainerState
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.semantics
import crow.ui.weight
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Markdown component policy for Raven replies: remote images render as a tap-to-load placeholder
 * naming the host so model-written Markdown cannot exfiltrate data via image URLs without an
 * explicit tap (`RAVEN-R8.md` Review decision 1).
 */
internal val RavenMarkdownComponents: MarkdownComponents =
    MarkdownComponents(remoteImages = RemoteImagePolicy.OnTap)

@Ui
internal fun MessageRow(
    @Once message: LiveMessage,
    isStreaming: Boolean,
    /** Only the last reply can be retried, and not while one streams (RAVEN.md R1: one log). */
    canRetry: Boolean,
    /**
     * Whether a subsequent reply has already absorbed this user message (`✓✓` seen vs `✓` sent).
     */
    isSeen: Boolean = false,
    @Once onRetry: () -> Unit,
    @Once onCopy: () -> Unit,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenImage: (MediaItem) -> Unit,
    /** Opens a link in the reply's text. */
    @Once onOpenLink: (url: String) -> Unit = {},
    /** Answers the approval the reply waits for ([LiveMessage.approval]). */
    @Once onAnswer: (approved: Boolean, grantDuration: GrantDuration) -> Unit = { _, _ -> },
    @Once onStartFresh: () -> Unit = {},
    /** Opens the per-run [PrivacyReceiptSheet] for this assistant reply (`RAVEN-R7.md` §7). */
    @Once onOpenReceipt: ((runId: String) -> Unit)? = null,
    @Once biometricAvailability: Read<BiometricAvailability>? = null,
    @Once onSetScreenLock: (() -> Unit)? = null,
    /**
     * The live `crow-ui` cards for this reply, marked tainted or not ([ReplyCards]); `null` draws
     * card fences as code.
     */
    @Once cards: ((tainted: Boolean) -> LensGenUiCards)? = null,
    /**
     * The file behind one of the message's [LiveMessage.photos], or `null` outside a raven's chat.
     */
    @Once photoFile: (path: String) -> File? = { null },
    @Once onOpenPhoto: (File) -> Unit = {},
    /** A search result to show in this chat; cleared once its words are selected on screen. */
    @Once focus: Signal<MessageFocusRequest?>? = null,
) {
    val selection = SelectionContainerState()
    if (focus != null) {
        val scope = currentCoroutineScope()
        effect({ focus.value?.takeIf { it.messageId == message.id } }) { request, _ ->
            if (request == null) return@effect
            val job = scope.launch {
                // The row was only just scrolled to: its text is there in a frame or two.
                withTimeoutOrNull(FOCUS_WAIT_MS) {
                    while (request.find.none(selection::find)) delay(FOCUS_RETRY_MS)
                }
                focus.value = null
            }
            onCleanup { job.cancel() }
        }
    }
    if (message.role == MessageRole.User) {
        val userStatus by {
            if (isSeen) AgentMessageStatus.Seen else AgentMessageStatus.Sent
        }
        AgentMessage(
            role = AgentMessageRole.User,
            status = userStatus,
            onCopy = onCopy,
            showUserActionsOnTap = true,
            attachments =
                if (message.photos.isNotEmpty()) {
                    { SentPhotos(message.photos.mapNotNull(photoFile), onOpenPhoto) }
                } else {
                    null
                },
            showUserBubble = message.text.value.isNotEmpty(),
            statusSlot = { s -> MessageStatusIndicator(status = s) },
        ) {
            SelectionContainer(state = selection) {
                Text(
                    text = message.text.value,
                    style = Lens.typography.body,
                    color = Lens.colors.foreground,
                )
            }
        }
    } else {
        val links = MarkdownCallbacks(onLinkClick = onOpenLink)
        // Not while a step runs (or waits on the person's approval, or resumes after a kill): its
        // row says what's happening.
        val thinkingLive by {
            message.status.value == MessageStatus.Streaming &&
                !message.resuming.value &&
                message.text.value.isEmpty() &&
                message.imagePrompt.value == null &&
                message.steps.value.none { it.state == StepState.Running }
        }
        val agentStatus by {
            when (message.status.value) {
                MessageStatus.Streaming -> AgentMessageStatus.Working
                MessageStatus.Complete -> AgentMessageStatus.Sent
                MessageStatus.Stopped -> AgentMessageStatus.Stopped
                MessageStatus.Refused,
                MessageStatus.Error -> AgentMessageStatus.Failed
            }
        }
        AgentMessage(
            role = AgentMessageRole.Assistant,
            status = agentStatus,
            showFooter = message.status.value != MessageStatus.Streaming,
            showCopy = message.text.value.isNotEmpty(),
            // Error and Refused turns already offer Retry inside InlineMessageNotice; keep the
            // footer Retry action for Stopped turns so two Retry buttons never appear together.
            showRetry = canRetry && message.status.value == MessageStatus.Stopped,
            canRetry = !isStreaming,
            onCopy = onCopy,
            onRetry = onRetry,
            actions =
                if (onOpenReceipt != null) {
                    {
                        if (message.runId.value != null) {
                            AgentActionButton(
                                symbol = Symbols.Rounded.ReceiptLong,
                                label = "Privacy receipt",
                                onClick = {
                                    message.runId.peek()?.let(onOpenReceipt)
                                },
                            )
                        }
                    }
                } else {
                    null
                },
            traces = {
                if (message.timerLabel.value != null) {
                    TimerWakePill(label = message.timerLabel.value.orEmpty())
                }
                if (message.senderLabel.value != null) {
                    SenderWakePill(label = message.senderLabel.value.orEmpty())
                }
                // Reasoning trace row: shimmering "Thinking" (no chevron before text), auto-opens
                // while reasoning streams, then "Thought for Ns" and auto-closes unless toggled.
                if (message.thinking.value.isNotEmpty() || thinkingLive) {
                    ReasoningBlock(
                        reasoning = message.thinking.value,
                        isStreaming = thinkingLive,
                        durationSeconds = message.thinkingDurationSeconds.value,
                        isError =
                            message.status.value == MessageStatus.Error ||
                                message.status.value == MessageStatus.Refused,
                    )
                }
                // What the raven did on the way: read a note, saved one. Steps are only added, so
                // each keeps its row (keyed by index) and its state updates in place.
                For(message.steps.value) { step ->
                    TraceRow(
                        title = step.title,
                        status =
                            when (step.state) {
                                StepState.Running -> TraceStatus.Running
                                StepState.Done -> TraceStatus.Completed
                                StepState.Failed -> TraceStatus.Error
                            },
                        description = step.detail,
                        hasDetails = step.sources.isNotEmpty(),
                        details = { SourceList(step.sources, onOpenLink) },
                    )
                }
                if (message.resuming.value && message.status.value == MessageStatus.Streaming) {
                    TraceRow(title = "Resuming…", status = TraceStatus.Running)
                }
            },
        ) {
            // Streaming assistant reply: renders incremental CommonMark + GFM + syntax-highlighted
            // code + math + Mermaid via crow-markdown with Lens theming; committed blocks never
            // re-render as new tokens stream into the tail.
            if (message.text.value.isNotEmpty()) {
                // A reply learns it read outside content when its turn is logged: the Markdown is
                // drawn again with tainted cards (their state is kept in ReplyCards).
                SelectionContainer(state = selection) {
                    if (message.tainted.value) {
                        AgentMarkdown(
                            text = message.text.value,
                            isStreaming = message.status.value == MessageStatus.Streaming,
                            components = RavenMarkdownComponents,
                            callbacks = links,
                            genUi = cards?.invoke(true),
                        )
                    } else {
                        AgentMarkdown(
                            text = message.text.value,
                            isStreaming = message.status.value == MessageStatus.Streaming,
                            components = RavenMarkdownComponents,
                            callbacks = links,
                            genUi = cards?.invoke(false),
                        )
                    }
                }
            }

            // The model answered with its image tool: the image (or its progress) follows the text.
            if (message.imagePrompt.value != null) ImageReply(message, onOpenImage)

            if (message.approval.value != null) {
                ApprovalPrompt(
                    message = message,
                    onAnswer = onAnswer,
                    onStartFresh = onStartFresh,
                    biometricAvailability = biometricAvailability,
                    onSetScreenLock = onSetScreenLock,
                )
            }

            if (message.status.value == MessageStatus.Stopped) {
                MessageStatusIndicator(status = AgentMessageStatus.Stopped)
            }

            if (
                message.status.value == MessageStatus.Refused ||
                    message.status.value == MessageStatus.Error
            ) {
                InlineMessageNotice(
                    isRefusal = message.status.value == MessageStatus.Refused,
                    message = message.errorMessage.value ?: "Request could not be completed.",
                    showSettingsAction =
                        message.errorKind.value == ChatErrorKind.Auth ||
                            message.errorKind.value == ChatErrorKind.MissingKey,
                    showRetry = canRetry,
                    onRetry = onRetry,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

/**
 * Compact rounded tag shown above a reply woken by a timer (`RAVEN-R6.md` §4). Uses rounded corners
 * (never pill/semicircle ends) per the shape rule.
 */
@Ui
private fun TimerWakePill(label: String) {
    val shape = ContinuousCornerShape(LensRadius.xs)
    Row(
        Modifier.background(Lens.colors.secondaryBackground, shape)
            .border(1.dp, Lens.colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            symbol = Symbols.Rounded.Schedule,
            size = 13.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
        Text(
            text = "Timer · $label",
            style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
            color = Lens.colors.mutedForeground,
        )
    }
}

/**
 * Compact rounded tag shown above a reply woken by another raven (`RAVEN-R8.md` §7). Uses
 * [LensRadius.xs] rounded corners matching [TimerWakePill].
 */
@Ui
private fun SenderWakePill(label: String) {
    val shape = ContinuousCornerShape(LensRadius.xs)
    Row(
        Modifier.background(Lens.colors.secondaryBackground, shape)
            .border(1.dp, Lens.colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            symbol = Symbols.Rounded.Send,
            size = 13.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
        Text(
            text = "From $label",
            style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
            color = Lens.colors.mutedForeground,
        )
    }
}

/** The pages a step read: each opens on a tap, after [onOpenLink] has had the person confirm it. */
@Ui
private fun SourceList(sources: List<ReplySource>, @Once onOpenLink: (url: String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        For(sources, key = { it.url }) { source ->
            Column(
                Modifier.fillMaxWidth()
                    .clickable { onOpenLink(source.url) }
                    .semantics(mergeDescendants = true) { role = Role.Button }
                    .padding(vertical = 6.dp)
            ) {
                Text(
                    text = source.title,
                    style = Lens.typography.subheadline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // The title is the page's own word for itself; where it leads is the host.
                Text(
                    text = source.host,
                    style = Lens.typography.caption1,
                    color = Lens.colors.mutedForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The approval [message]'s reply waits for: what the raven wants to do, and why it asks. */
@Ui
private fun ApprovalPrompt(
    @Once message: LiveMessage,
    @Once onAnswer: (approved: Boolean, grantDuration: GrantDuration) -> Unit,
    @Once onStartFresh: () -> Unit,
    @Once biometricAvailability: Read<BiometricAvailability>?,
    @Once onSetScreenLock: (() -> Unit)?,
) {
    val processHost = LocalProcessHost.current
    val appHost = LocalAppHost.current
    val permissions = processHost?.permissions
    val confirmation by {
        val req = message.approval.value
        if (req == null || !req.requiresBiometrics || req.kind == ApprovalKind.PhonePoolMissing) {
            ApprovalConfirmation.Tap
        } else {
            when (biometricAvailability?.value) {
                BiometricAvailability.StrongBiometric -> ApprovalConfirmation.Biometrics
                BiometricAvailability.DeviceCredentialOnly -> ApprovalConfirmation.ScreenLock
                BiometricAvailability.NoDeviceLock,
                BiometricAvailability.Unavailable,
                null -> ApprovalConfirmation.NoScreenLock
            }
        }
    }
    val grantOsLabel by {
        val req = message.approval.value
        val perms = permissions
        if (perms != null && req?.kind == ApprovalKind.PhonePoolMissing) {
            PhonePermissions.grantLabel(req.missingCapabilities, perms)
        } else {
            "Grant permission"
        }
    }
    val onGrantOsPermission: (() -> Unit)? =
        if (permissions != null) {
            {
                val req = message.approval.peek()
                if (req != null && req.kind == ApprovalKind.PhonePoolMissing) {
                    PhonePermissions.grantMissingOrOpenSettings(
                        missingCapabilities = req.missingCapabilities,
                        permissions = permissions,
                        appHost = appHost,
                    )
                }
            }
        } else {
            null
        }
    ApprovalCard(
        title = message.approval.value?.title.orEmpty(),
        actionSummary = message.approval.value?.summary.orEmpty(),
        onApprove = { onAnswer(true, GrantDuration.Once) },
        onDeny = { onAnswer(false, GrantDuration.Once) },
        provenance =
            if (message.approval.value?.untrusted == true) Provenance.Untrusted
            else Provenance.Trusted,
        enabled = message.approval.value?.confirming != true,
        approveLabel = "Allow",
        kind = message.approval.value?.kind ?: ApprovalKind.Action,
        grantDurations = message.approval.value?.grantDurations.orEmpty(),
        onApproveWithDuration = { duration -> onAnswer(true, duration) },
        confirmation = confirmation,
        alwaysAskCategory = message.approval.value?.alwaysAskCategory,
        onSetScreenLock = onSetScreenLock,
        onGrantOsPermission = onGrantOsPermission,
        grantOsPermissionLabel = grantOsLabel,
        details = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = message.approval.value?.reason.orEmpty(),
                    style = Lens.typography.subheadline,
                    color = Lens.colors.mutedForeground,
                )
                if (!message.approval.value?.feedback.isNullOrBlank()) {
                    Text(
                        text = message.approval.value?.feedback.orEmpty(),
                        style = Lens.typography.subheadline,
                        color = Lens.colors.orange,
                    )
                }
                if (message.approval.value?.canStartFresh == true) {
                    Button(
                        onClick = onStartFresh,
                        variant = ButtonVariant.Link,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Start fresh")
                    }
                }
            }
        },
    )
}

@Ui
private fun InlineMessageNotice(
    isRefusal: Boolean,
    message: String,
    showSettingsAction: Boolean,
    showRetry: Boolean,
    @Once onRetry: () -> Unit,
    @Once onOpenSettings: () -> Unit,
) {
    val tone by { if (isRefusal) Lens.colors.orange else Lens.colors.destructive }
    val shape = ContinuousCornerShape(LensRadius.lg)
    Row(
        Modifier.fillMaxWidth()
            .background(tone.withAlpha(if (Lens.colors.dark) 0.14f else 0.07f), shape)
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            symbol = Symbols.Rounded.Error,
            size = 20.dp,
            tint = tone,
            style = SymbolStyle.Filled,
            contentDescription = null,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (isRefusal) "It declined to answer" else "That didn't go through",
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.foreground,
            )
            Text(
                text = message,
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
            )
            if (showRetry || showSettingsAction) {
                Row(
                    Modifier.padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showSettingsAction) {
                        Button(onClick = onOpenSettings, size = ButtonSize.Sm) {
                            Text("Connections")
                        }
                    }
                    if (showRetry) {
                        Button(
                            onClick = onRetry,
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                        ) {
                            Icon(Symbols.Rounded.Refresh, size = 16.dp, contentDescription = null)
                            Text("Retry")
                        }
                    }
                }
            }
        }
    }
}

/** How long a row waits for its text before it gives up on showing a search result's words. */
private const val FOCUS_WAIT_MS = 1_000L
private const val FOCUS_RETRY_MS = 16L
