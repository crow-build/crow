package crow.raven.conversation

import crow.lens.Lens
import crow.lens.LensGlass
import crow.raven.chrome.ComposerGlassShape
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.derived
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.AddPhotoAlternate
import crow.symbols.rounded.ArrowUpward
import crow.symbols.rounded.Close
import crow.symbols.rounded.Mic
import crow.symbols.rounded.Stop
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Capitalization
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FocusRequester
import crow.ui.Icon
import crow.ui.KeyboardOptions
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.focusRequester
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.heightIn
import crow.ui.minimumTouchTarget
import crow.ui.onPlaced
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

@Ui
internal fun ChatComposerBar(
    @Once composer: TextState,
    isStreaming: Boolean,
    /**
     * When `true` (raven conversations), the one button turns from Stop back into Send as soon as
     * the person types during a run, so the text steers that run (`RAVEN-R6.md` §2). Legacy chats
     * show Stop for the whole reply.
     */
    canSteer: Boolean = false,
    /** Dismissible `Screen · <AppName>` label shown above the composer, or `null` when none. */
    screenAttachmentLabel: String? = null,
    @Once onDismissScreenAttachment: () -> Unit = {},
    /** Dismissible untrusted shared text/URL and/or image chips shown above the composer. */
    shareAttachment: AttachedShareContext? = null,
    @Once onDismissShareText: () -> Unit = {},
    @Once onDismissShareImage: (workspaceRelativePath: String) -> Unit = {},
    /** Whether there's a photo button: not in a chat from before ravens. */
    canAddPhotos: Boolean = false,
    /** Opens the photo picker. */
    @Once onAddPhotos: () -> Unit = {},
    /** How many picked photos are still being prepared: each holds its place with a spinner. */
    preparingPhotos: Int = 0,
    /** Why the attached photos won't be seen ("Llama 4 can't see photos."), or `null`. */
    photoWarning: String? = null,
    @Once composerFocusRequester: FocusRequester? = null,
    @Once onComposerPlaced: () -> Unit = {},
    /** The mic's dictation, or `null` for no mic button. */
    @Once dictation: ComposerDictation? = null,
    /**
     * The mic was tapped: the screen checks the microphone permission, then toggles [dictation].
     */
    @Once onMic: () -> Unit = {},
    @Once onDictationProblemAction: (DictationProblemAction) -> Unit = {},
    @Once onSend: () -> Unit,
    @Once onStop: () -> Unit,
) {
    val canSend = derived {
        composer.text.trim().isNotEmpty() || (shareAttachment?.hasContent == true)
    }
    val hasAttachments = derived {
        screenAttachmentLabel != null || (shareAttachment?.hasContent == true) || preparingPhotos > 0
    }
    val shareTextLabel = derived { shareAttachment?.textChipLabel }
    val shareImages = derived { shareAttachment?.images.orEmpty() }
    // One button, never two: Stop while a reply streams, unless there's text or a share to send.
    val showStop = derived { isStreaming && !(canSteer && canSend.value) }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasAttachments.value) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (screenAttachmentLabel != null) {
                    ScreenAttachmentChip(
                        label = screenAttachmentLabel,
                        onDismiss = onDismissScreenAttachment,
                    )
                }
                if (shareTextLabel.value != null) {
                    ShareTextChip(
                        label = shareTextLabel.value ?: "",
                        onDismiss = onDismissShareText,
                    )
                }
                For(shareImages.value, key = { it.workspaceRelativePath }) { image ->
                    ShareImageChip(
                        image = image,
                        onDismiss = { onDismissShareImage(image.workspaceRelativePath) },
                    )
                }
                For(List(preparingPhotos) { it }) { PreparingPhotoTile() }
            }
        }
        if (photoWarning != null && shareImages.value.isNotEmpty()) {
            Text(
                text = photoWarning.orEmpty(),
                modifier = Modifier.padding(horizontal = 8.dp),
                style = Lens.typography.footnote,
                color = Lens.colors.mutedForeground,
            )
        }
        val problem = derived { dictation?.problem?.value }
        if (dictation != null && problem.value != null) {
            DictationProblemLine(
                problem = problem.value ?: DictationProblem.Failed,
                onAction = onDictationProblemAction,
                onDismiss = dictation::dismissProblem,
            )
        }
        Row(
            Modifier.fillMaxWidth()
                .glass(
                    style = { Lens.glass.chrome },
                    shape = ComposerGlassShape,
                )
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (canAddPhotos) {
                ButtonBase(
                    onClick = onAddPhotos,
                    modifier = Modifier.size(40.dp).minimumTouchTarget().contentDescription("Add photos"),
                    style =
                        style {
                            shape(CircleShape)
                            pressed { background { Lens.colors.tertiaryFill } }
                            disabled { alpha(0.38f) }
                        },
                    enabled = shareImages.value.size + preparingPhotos < ShareAttachments.MAX_IMAGES,
                ) {
                    Icon(
                        symbol = Symbols.Rounded.AddPhotoAlternate,
                        size = 22.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                }
            } else {
                Box(Modifier.size(width = 0.dp, height = 40.dp))
            }
            VerticalScroll(
                Modifier.weight(1f).heightIn(min = 36.dp, max = 120.dp).padding(vertical = 6.dp)
            ) {
                val fieldModifier =
                    if (composerFocusRequester != null) {
                        Modifier.fillMaxWidth()
                            .focusRequester(composerFocusRequester)
                            .onPlaced { _, _, _, _ -> onComposerPlaced() }
                    } else {
                        Modifier.fillMaxWidth()
                    }
                TextField(
                    state = composer,
                    modifier = fieldModifier,
                    style = Lens.typography.body,
                    keyboardOptions = KeyboardOptions(capitalization = Capitalization.Sentences),
                    singleLine = false,
                    placeholder = {
                        Text(
                            text = "Message…",
                            style = Lens.typography.body,
                            color = Lens.colors.mutedForeground,
                        )
                    },
                )
            }

            if (dictation != null) {
                MicButton(dictation = dictation, onClick = onMic)
            }

            if (showStop.value) {
                ButtonBase(
                    onClick = onStop,
                    modifier =
                        Modifier.size(40.dp)
                            .minimumTouchTarget()
                            .contentDescription("Stop")
                            .glass(
                                style = { LensGlass.prominent(Lens.colors.foreground) },
                                shape = CircleShape,
                            ),
                    style = style { shape(CircleShape) },
                ) {
                    Box(
                        Modifier.size(12.dp)
                            .background(Lens.colors.background, RoundedCornerShape(3.dp))
                    )
                }
            } else {
                ButtonBase(
                    onClick = onSend,
                    modifier =
                        Modifier.size(40.dp)
                            .minimumTouchTarget()
                            .contentDescription("Send")
                            .glass(
                                style = {
                                    if (canSend.value) {
                                        LensGlass.prominent(Lens.colors.accent)
                                    } else {
                                        Lens.glass.control.copy(interactive = false)
                                    }
                                },
                                shape = CircleShape,
                            ),
                    style =
                        style {
                            shape(CircleShape)
                            disabled { alpha(0.45f) }
                        },
                    enabled = canSend.value,
                ) {
                    Icon(
                        symbol = Symbols.Rounded.ArrowUpward,
                        size = 22.dp,
                        tint =
                            if (canSend.value) Lens.colors.onAccent else Lens.colors.tertiaryLabel,
                        contentDescription = null,
                    )
                }
            }
        }
    }
}

/**
 * The composer's mic: a circle that starts dictation, turns into stop while listening (pulsing with
 * the voice), and waits while Whisper transcribes.
 */
@Ui
private fun MicButton(@Once dictation: ComposerDictation, @Once onClick: () -> Unit) {
    val listening = dictation.listening
    val transcribing = dictation.transcribing
    ButtonBase(
        onClick = onClick,
        modifier =
            Modifier.size(40.dp)
                .minimumTouchTarget()
                .contentDescription(
                    when {
                        listening.value -> "Stop dictation"
                        transcribing.value -> "Transcribing"
                        else -> "Dictate"
                    }
                )
                .graphicsLayer {
                    val pulse = 1f + 0.18f * dictation.level.value
                    scaleX = pulse
                    scaleY = pulse
                }
                .glass(
                    style = {
                        if (listening.value) LensGlass.prominent(Lens.colors.accent)
                        else Lens.glass.control.copy(interactive = false)
                    },
                    shape = CircleShape,
                ),
        style =
            style {
                shape(CircleShape)
                disabled { alpha(0.45f) }
            },
        enabled = !transcribing.value,
    ) {
        Icon(
            symbol = if (listening.value) Symbols.Rounded.Stop else Symbols.Rounded.Mic,
            size = 20.dp,
            tint = if (listening.value) Lens.colors.onAccent else Lens.colors.label,
            contentDescription = null,
        )
    }
}

/** One short line above the composer saying why dictation stopped, with what the person can do. */
@Ui
private fun DictationProblemLine(
    problem: DictationProblem,
    @Once onAction: (DictationProblemAction) -> Unit,
    @Once onDismiss: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = problem.message,
            style = Lens.typography.footnote,
            color = Lens.colors.mutedForeground,
            modifier = Modifier.weight(1f),
        )
        if (problem.action != null) {
            ButtonBase(
                onClick = { problem.action?.let(onAction) },
                modifier =
                    Modifier.minimumTouchTarget()
                        .glass(
                            style = { Lens.glass.control },
                            shape = RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                style = style { shape(RoundedCornerShape(10.dp)) },
            ) {
                Text(
                    text = problem.action?.label.orEmpty(),
                    style = Lens.typography.footnote,
                    color = Lens.colors.accent,
                )
            }
        }
        ButtonBase(
            onClick = onDismiss,
            modifier = Modifier.size(28.dp).minimumTouchTarget().contentDescription("Dismiss"),
            style = style { shape(CircleShape) },
        ) {
            Icon(
                symbol = Symbols.Rounded.Close,
                size = 16.dp,
                tint = Lens.colors.mutedForeground,
                contentDescription = null,
            )
        }
    }
}
