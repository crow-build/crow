package crow.raven.conversation

import android.Manifest
import android.os.Handler
import android.os.Looper
import crow.agent.AgentProfile
import crow.agent.PrivacyReceipt
import crow.genui.GenUiSpec
import crow.lens.AlertDialog
import crow.lens.Lens
import crow.lens.LensColors
import crow.lens.LensRadius
import crow.raven.backend.Transcriber
import crow.raven.backend.WhisperTranscriber
import crow.raven.chrome.BottomEdge
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.PAGE_WIDTH
import crow.raven.chrome.TopEdge
import crow.raven.chrome.pageMargins
import crow.raven.connect.ConnectOpenRouter
import crow.raven.connect.OpenRouterConnector
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.MediaItem
import crow.raven.models.ModelCatalog
import crow.raven.models.ModelPicker
import crow.raven.notify.ApprovalFocusRequest
import crow.raven.ravens.RavenPortrait
import crow.raven.ravens.Ravens
import crow.raven.ravens.suggestionsFor
import crow.raven.safety.PrivacyReceiptSheet
import crow.raven.settings.SettingsPage
import crow.runtime.For
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.PermissionStatus
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentCoroutineScope
import crow.signals.derived
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.KeyboardArrowDown
import crow.symbols.rounded.Menu
import crow.symbols.rounded.NorthWest
import crow.symbols.rounded.PhotoLibrary
import crow.symbols.rounded.RestartAlt
import crow.system.dictation
import crow.system.permissions
import crow.system.voiceRecorder
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.FocusRequester
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.StickToBottomState
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.appContext
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.copyToClipboard
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.plus
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.stickToBottom
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.widthIn
import crow.ui.windowInsets
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The chat page: the open thread, one log, streaming with [StickToBottomState] (it follows the
 * bottom until the user drags away; "Jump to latest" resumes), per-message actions (copy, retry a
 * reply that didn't complete), and a Liquid Glass composer that rides the keyboard.
 */
@Ui
internal fun ConversationScreen(
    @Once state: ConversationState,
    @Once ravens: Ravens,
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once connector: OpenRouterConnector,
    @Once approvalFocus: Read<ApprovalFocusRequest?>? = null,
    @Once composerFocus: Read<ComposerFocusRequest?>? = null,
    @Once messageFocus: Signal<MessageFocusRequest?>? = null,
    @Once screenAttachment: Read<AttachedScreenContext?>? = null,
    /** Drops the screen chip after a send or `×`; the relay entry was consumed when it appeared. */
    @Once onClearScreenAttachment: () -> Unit = {},
    /** Untrusted incoming share waiting above this raven's composer (`SHARE-TARGETS.md` §7). */
    @Once shareAttachment: Read<AttachedShareContext?>? = null,
    @Once onDismissShareText: () -> Unit = {},
    @Once onDismissShareImage: (workspaceRelativePath: String) -> Unit = {},
    /** Clears the share chip after a successful send without deleting staged workspace files. */
    @Once onConsumeShareAttachment: () -> Unit = {},
    /** Opens the photo picker for the open raven; `null` leaves the photo button out. */
    @Once onAddPhotos: (() -> Unit)? = null,
    /** How many picked photos are still being prepared for this raven. */
    @Once preparingPhotos: Read<Int>? = null,
    /** The model list, to say when a raven's model can't see the photos attached. */
    @Once models: ModelCatalog? = null,
    @Once onOpenPhoto: (File) -> Unit = {},
    @Once onOpenRavens: () -> Unit,
    @Once onOpenMedia: () -> Unit,
    @Once onOpenSettings: (SettingsPage) -> Unit,
    @Once onOpenImage: (MediaItem) -> Unit,
    /** Turns a Whisper recording into text; `null` uses Whisper on fal with [keys]' fal key. */
    @Once transcriber: Transcriber? = null,
) {
    val haptics = hapticFeedback()
    val context = appContext()
    val density = displayDensity()
    val listState = LazyListState()
    val stickToBottom = StickToBottomState(listState)
    val composer = TextState("")
    val process = LocalProcessHost.current
    val appHost = LocalAppHost.current
    val mainHandler = Handler(Looper.getMainLooper())
    val dictation = process?.let {
        ComposerDictation(
            composer = composer,
            dictation = it.dictation,
            recorder = it.voiceRecorder,
            transcriber = transcriber ?: WhisperTranscriber(apiKey = keys.fal::getKey),
            engine = settings.dictationEngine,
            audioFile = File(context.cacheDir, "dictation.m4a"),
            post = { block -> mainHandler.post(block) },
        )
    }

    /** The mic: asks for the microphone once if needed; a refusal shows as the problem line. */
    fun onMic() {
        val d = dictation ?: return
        if (d.listening.peek()) {
            haptics.perform(HapticType.Light)
            d.stop()
            return
        }
        haptics.perform(HapticType.Light)
        val status = process?.permissions?.status(Manifest.permission.RECORD_AUDIO)?.peek()
        if (status == PermissionStatus.Denied && appHost != null) {
            appHost.requestPermission(Manifest.permission.RECORD_AUDIO) { d.start() }
        } else {
            d.start()
        }
    }

    fun onDictationProblemAction(action: DictationProblemAction) {
        dictation?.dismissProblem()
        when (action) {
            DictationProblemAction.AllowMicrophone -> {
                val status = process?.permissions?.status(Manifest.permission.RECORD_AUDIO)?.peek()
                if (status == PermissionStatus.PermanentlyDenied || appHost == null) {
                    process?.permissions?.openAppSettings()
                } else {
                    onMic()
                }
            }
            DictationProblemAction.UseWhisper -> onOpenSettings(SettingsPage.PicturesAndVoice)
            DictationProblemAction.AddFalKey -> onOpenSettings(SettingsPage.Connections)
        }
    }

    val composerFocusRequester = FocusRequester()
    var lastComposerFocusSeq = 0L
    val scope = currentCoroutineScope()
    val receiptSheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
    val activeReceipts = signal<List<PrivacyReceipt>>(emptyList())
    val loadingReceipts = signal(false)
    var receiptLoadJob: Job? = null
    onCleanup { receiptLoadJob?.cancel() }

    fun openReceipt(runId: String) {
        receiptLoadJob?.cancel()
        activeReceipts.value = emptyList()
        loadingReceipts.value = true
        receiptSheet.show()
        receiptLoadJob = scope.launch {
            try {
                val loaded = state.readReceipts(runId)
                activeReceipts.value = loaded
                loadingReceipts.value = false
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                activeReceipts.value = emptyList()
                loadingReceipts.value = false
            }
        }
    }
    // The composer floats over the list; its height (without the inset padding) keeps the newest
    // line clear of it while the list itself runs under the status, navigation and IME areas.
    val composerHeightPx = signal(0)
    val listPadding =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime) +
            pageMargins() +
            object : PaddingValues {
                override val start: Dp
                    get() = 16.dp

                override val end: Dp
                    get() = 16.dp

                override val top: Dp
                    get() = 64.dp

                override val bottom: Dp
                    get() = (composerHeightPx.value / density + 8f).dp
            }

    // The raven whose conversation this is; null for a chat from before ravens.
    val raven = derived {
        state.activeConversationId.value?.let(Ravens::ravenIdOf)?.let(ravens::byId)
    }
    val headerTitle = derived {
        raven.value?.identity?.name ?: state.currentConversation()?.title ?: Turns.DEFAULT_TITLE
    }
    val isEmpty = derived { state.messages.value.isEmpty() }

    // Opening another thread (or a new one) lands on its newest message without a visible scroll.
    renderEffect({ state.activeConversationId.value }) { _, previous ->
        if (previous != null) dictation?.cancel() // another conversation: this dictation ends
        if (previous != null || state.messages.peek().isNotEmpty())
            stickToBottom.jumpToBottom(animate = false)
    }

    // Deep links to an approval (`raven://agent/<id>/approval/<aprId>`) scroll the pending
    // approval card into view even when this raven was already open and scrolled up.
    if (approvalFocus != null) {
        renderEffect({ approvalFocus.value }) { req, _ ->
            if (req == null || req.conversationId != state.activeConversationId.peek())
                return@renderEffect
            val msgs = state.messages.peek()
            val idx = msgs.indexOfLast { it.approval.peek() != null }
            if (idx in 0 until msgs.lastIndex) {
                listState.scrollToItem(idx)
            } else {
                stickToBottom.jumpToBottom(animate = false)
            }
        }
    }

    // A search result: its message comes into view, then its row finds the words (MessageRow).
    if (messageFocus != null) {
        renderEffect({ messageFocus.value }) { request, _ ->
            if (request == null) return@renderEffect
            val at = state.messages.peek().indexOfFirst { it.id == request.messageId }
            if (at < 0) return@renderEffect
            stickToBottom.unstick()
            listState.scrollToItem(at)
        }
    }

    fun tryFocusComposer() {
        val req = composerFocus?.peek() ?: return
        if (req.sequence == lastComposerFocusSeq) return
        if (req.conversationId != state.activeConversationId.peek()) return
        if (composerFocusRequester.requestFocus()) {
            lastComposerFocusSeq = req.sequence
        }
    }

    if (composerFocus != null) {
        effect({ composerFocus.value to state.activeConversationId.value }) { _, _ ->
            tryFocusComposer()
        }
    }

    val activeScreenAttachment = derived {
        val attached = screenAttachment?.value ?: return@derived null
        attached.takeIf { it.conversationId == state.activeConversationId.value }
    }
    val activeShareAttachment = derived {
        val attached = shareAttachment?.value ?: return@derived null
        attached.takeIf { it.conversationId == state.activeConversationId.value && it.hasContent }
    }

    val photoWarning = derived {
        val open = raven.value ?: return@derived null
        val model = open.model ?: settings.modelId.value
        if (models == null || models.seesPictures(model)) return@derived null
        "${ModelPicker.name(model, models.models.value)} can't see photos. Pick another model for " +
            "${open.identity.name} to use them."
    }

    fun submitComposer() {
        // A photo still being prepared would miss the message it was picked for.
        if ((preparingPhotos?.peek() ?: 0) > 0) return
        val text = composer.text.trim()
        val openConvId = state.activeConversationId.peek()
        val attachedShare =
            shareAttachment?.peek()?.takeIf { it.conversationId == openConvId && it.hasContent }
        if (
            (text.isEmpty() && attachedShare == null) ||
                (state.isStreaming.peek() && !state.canSteer.peek())
        ) {
            return
        }
        val attachedScreen = screenAttachment?.peek()?.takeIf { it.conversationId == openConvId }
        haptics.perform(HapticType.Light)
        // Sending ends dictation. Clearing the field below cancels it too, except when the field
        // is already empty (a share sent on its own), so cancel here.
        dictation?.cancel()
        composer.setText("")
        stickToBottom.jumpToBottom(animate = false)
        if (state.send(text, attachedScreen = attachedScreen, attachedShare = attachedShare)) {
            if (attachedScreen != null) onClearScreenAttachment()
            if (attachedShare != null) onConsumeShareAttachment()
        }
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().stickToBottom(stickToBottom),
            state = listState,
            contentPadding = listPadding,
        ) {
            itemsIndexed(state.messages.value, key = { _, msg -> msg.id }) { index, msg ->
                Column {
                    // A reply drawn from the store is replaced, under the same id, by the live one
                    // its raven's recovery opens. A row reads its message once, so it starts over.
                    For(listOf(msg), key = { it }) { message ->
                        MessageRow(
                            message = message,
                            isStreaming = state.isStreaming.value,
                            canRetry =
                                !state.isStreaming.value &&
                                    state.messages.value.lastOrNull()?.id == message.id,
                            isSeen = state.isUserMessageSeenAt(index),
                            onRetry = {
                                haptics.perform(HapticType.Light)
                                stickToBottom.jumpToBottom(animate = false)
                                state.retry(message.id)
                            },
                            // Cards copy as their fallback text, never as raw JSON lines.
                            onCopy = {
                                context.copyToClipboard(
                                    GenUiSpec.extractFallbackText(message.text.peek())
                                )
                            },
                            onOpenSettings = { onOpenSettings(SettingsPage.Connections) },
                            onOpenImage = onOpenImage,
                            onOpenLink = { url -> state.openLink(message, url) },
                            onAnswer = { approved, duration ->
                                haptics.perform(HapticType.Light)
                                state.answer(approved, duration)
                            },
                            onStartFresh = {
                                haptics.perform(HapticType.Medium)
                                state.startFresh()
                            },
                            onOpenReceipt = { runId ->
                                haptics.perform(HapticType.Light)
                                openReceipt(runId)
                            },
                            biometricAvailability = state.biometricAvailability,
                            onSetScreenLock = {
                                haptics.perform(HapticType.Light)
                                state.openSecuritySettings()
                            },
                            cards = { tainted -> state.cardsFor(message, tainted) },
                            photoFile = { path ->
                                Ravens.ravenIdOf(message.conversationId)?.let { id ->
                                    File(ravens.directory.home(id).workspace, path)
                                }
                            },
                            onOpenPhoto = onOpenPhoto,
                            focus = messageFocus,
                        )
                        if (message.freshAfter.value) FreshDivider()
                    }
                }
            }
        }

        if (isEmpty.value) {
            EmptyConversationPrompt(
                raven = raven.value,
                settings = settings,
                keys = keys,
                connector = connector,
                bottomPadding = composerHeightPx,
                onSuggestion = { text ->
                    haptics.perform(HapticType.Selection)
                    composer.setText(text)
                    composerFocusRequester.requestFocus()
                },
            )
        }

        TopEdge(Modifier.align(Alignment.TopCenter), page = LensColors::background)
        BottomEdge(
            Modifier.align(Alignment.BottomCenter),
            page = LensColors::background,
            height = { (composerHeightPx.value / density + 12f).dp },
        )

        // The composer and "Jump to latest" float over the list, above the navigation bar and IME.
        Column(
            Modifier.fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!stickToBottom.isStuck && !isEmpty.value) {
                GlassIconButton(
                    symbol = Symbols.Rounded.KeyboardArrowDown,
                    contentDescription = "Jump to latest",
                    onClick = {
                        haptics.perform(HapticType.Selection)
                        stickToBottom.jumpToBottom(animate = true)
                    },
                )
            }
            Box(
                Modifier.widthIn(max = PAGE_WIDTH).fillMaxWidth().onSizeChanged { _, height ->
                    composerHeightPx.value = height
                }
            ) {
                ChatComposerBar(
                    composer = composer,
                    isStreaming = state.isStreaming.value,
                    canSteer = state.canSteer.value,
                    screenAttachmentLabel = activeScreenAttachment.value?.chipLabel,
                    onDismissScreenAttachment = {
                        haptics.perform(HapticType.Selection)
                        onClearScreenAttachment()
                    },
                    shareAttachment = activeShareAttachment.value,
                    onDismissShareText = {
                        haptics.perform(HapticType.Selection)
                        onDismissShareText()
                    },
                    onDismissShareImage = { relPath ->
                        haptics.perform(HapticType.Selection)
                        onDismissShareImage(relPath)
                    },
                    canAddPhotos = onAddPhotos != null && raven.value != null,
                    onAddPhotos = {
                        haptics.perform(HapticType.Light)
                        onAddPhotos?.invoke()
                    },
                    preparingPhotos = preparingPhotos?.value ?: 0,
                    photoWarning = photoWarning.value,
                    composerFocusRequester = composerFocusRequester,
                    onComposerPlaced = ::tryFocusComposer,
                    dictation = dictation,
                    onMic = ::onMic,
                    onDictationProblemAction = ::onDictationProblemAction,
                    onSend = ::submitComposer,
                    onStop = {
                        haptics.perform(HapticType.Medium)
                        state.stop()
                    },
                )
            }
        }

        // Floating glass top chrome: the way to the ravens with the raven's name, Start fresh, and
        // media. A raven has one conversation, so there's no new-chat button.
        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The ravens button and the title share one pill (the menu belongs to the title); it
            // takes what's left and no more, so the media button stays at the edge.
            Box(Modifier.weight(1f)) {
                GlassActionPill(
                    symbol = Symbols.Rounded.Menu,
                    contentDescription = "Ravens",
                    title = headerTitle.value,
                    onClick = onOpenRavens,
                )
            }
            if (raven.value != null && state.canStartFresh.value) {
                GlassIconButton(
                    symbol = Symbols.Rounded.RestartAlt,
                    contentDescription = "Start fresh",
                    onClick = {
                        haptics.perform(HapticType.Medium)
                        state.startFresh()
                    },
                )
            }
            GlassIconButton(
                symbol = Symbols.Rounded.PhotoLibrary,
                contentDescription = "Media",
                onClick = onOpenMedia,
            )
        }

        PrivacyReceiptSheet(
            receipts = activeReceipts,
            loading = loadingReceipts,
            state = receiptSheet,
            onDismiss = { receiptSheet.hide() },
        )

        // A card built from outside content shows exactly what it would send or open first.
        AlertDialog(
            open = state.cardConfirm.value != null,
            onDismissRequest = { state.answerCard(confirmed = false) },
            title = state.cardConfirm.value?.title.orEmpty(),
            message = state.cardConfirm.value?.body.orEmpty(),
            confirm = state.cardConfirm.value?.confirm.orEmpty(),
            onConfirm = { state.answerCard(confirmed = true) },
        )
    }
}

/**
 * A conversation with no messages yet: the raven says hello (a chat from before ravens just asks).
 * Without an OpenRouter account it offers to connect one; with one, a few things to try.
 */
@Ui
private fun EmptyConversationPrompt(
    raven: AgentProfile?,
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once connector: OpenRouterConnector,
    @Once bottomPadding: Read<Int>,
    @Once onSuggestion: (String) -> Unit,
) {
    val density = displayDensity()
    val needsAccount = derived {
        settings.backend.value == BackendMode.OpenRouter && !keys.openRouter.hasKey.value
    }
    // The room left between the top bar and the composer, which rides the keyboard: with the
    // keyboard up the content stays above it, and scrolls if it doesn't fit.
    val room =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime) +
            object : PaddingValues {
                override val start: Dp
                    get() = 32.dp

                override val end: Dp
                    get() = 32.dp

                override val top: Dp
                    get() = 64.dp

                override val bottom: Dp
                    get() = (bottomPadding.value / density).dp
            }
    Box(Modifier.fillMaxSize().padding(room), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 340.dp)
                .verticalScroll(ScrollState())
                .padding(horizontal = 4.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (raven != null) {
                RavenPortrait(
                    identity = raven.identity,
                    sizeDp = 88f,
                    modifier = Modifier.padding(top = 32.dp, bottom = 16.dp),
                )
                Text(
                    text = "Hi, I'm ${raven.identity.name}.",
                    style = Lens.typography.title2.copy(textAlign = TextAlign.Center),
                    color = Lens.colors.foreground,
                )
            }
            Text(
                text =
                    if (needsAccount.value)
                        "Connect an OpenRouter account and I can answer. You pay OpenRouter for what you use."
                    else "What can I help with?",
                style =
                    (if (raven != null) Lens.typography.body else Lens.typography.title2).copy(
                        textAlign = TextAlign.Center
                    ),
                color = if (raven != null) Lens.colors.mutedForeground else Lens.colors.foreground,
            )
            if (needsAccount.value) {
                ConnectOpenRouter(connector, Modifier.padding(top = 4.dp))
            } else {
                Column(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (suggestion in suggestionsFor(raven?.identity?.avatar)) {
                        SuggestionRow(suggestion, onClick = { onSuggestion(suggestion) })
                    }
                }
            }
        }
    }
}

/** One thing to say first; the arrow says it goes to the composer, not off to the raven yet. */
@Ui
private fun SuggestionRow(@Once text: String, @Once onClick: () -> Unit) {
    val shape = ContinuousCornerShape(LensRadius.lg)
    Row(
        Modifier.fillMaxWidth()
            .background(Lens.colors.secondaryBackground, shape)
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = Lens.typography.callout,
            color = Lens.colors.foreground,
            modifier = Modifier.weight(1f),
        )
        Icon(
            symbol = Symbols.Rounded.NorthWest,
            size = 18.dp,
            tint = Lens.colors.tertiaryLabel,
            contentDescription = null,
        )
    }
}

/**
 * Where the person started fresh: the raven doesn't see the messages above (they stay here for the
 * person).
 */
@Ui
private fun FreshDivider() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(Lens.colors.border))
        Text(
            "Started fresh · it doesn't see the messages above",
            style = Lens.typography.footnote,
            color = Lens.colors.mutedForeground,
        )
        Box(Modifier.weight(1f).height(1.dp).background(Lens.colors.border))
    }
}
