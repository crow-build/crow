package crow.raven.conversation

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.StatusBarGlass
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.MediaItem
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.renderEffect
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.KeyboardArrowDown
import crow.symbols.rounded.Menu
import crow.symbols.rounded.PhotoLibrary
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.HapticType
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.StickToBottomState
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.appContext
import crow.ui.background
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
import crow.ui.weight
import crow.ui.widthIn
import crow.ui.windowInsets

/**
 * The chat page: the open thread, one log, streaming with [StickToBottomState] (it follows the
 * bottom until the user drags away; "Jump to latest" resumes), per-message actions (copy, retry a
 * reply that didn't complete), and a Liquid Glass composer that rides the keyboard.
 */
@Ui
internal fun ConversationScreen(
    @Once state: ConversationState,
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once onOpenThreads: () -> Unit,
    @Once onOpenMedia: () -> Unit,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    val haptics = hapticFeedback()
    val context = appContext()
    val density = displayDensity()
    val listState = LazyListState()
    val stickToBottom = StickToBottomState(listState)
    val composer = TextState("")
    // The composer floats over the list; its height (without the inset padding) keeps the newest
    // line clear of it while the list itself runs under the status, navigation and IME areas.
    val composerHeightPx = signal(0)
    val listPadding =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime) +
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

    val headerTitle = derived {
        state.currentConversation()?.title ?: Turns.DEFAULT_TITLE
    }
    val isEmpty = derived { state.messages.value.isEmpty() }

    // Opening another thread (or a new one) lands on its newest message without a visible scroll.
    renderEffect({ state.activeConversationId.value }) { _, previous ->
        if (previous != null || state.messages.peek().isNotEmpty())
            stickToBottom.jumpToBottom(animate = false)
    }

    fun submitComposer() {
        val text = composer.text.trim()
        if (text.isEmpty() || state.isStreaming.peek()) return
        haptics.perform(HapticType.Light)
        composer.setText("")
        stickToBottom.jumpToBottom(animate = false)
        state.send(text)
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().stickToBottom(stickToBottom),
            state = listState,
            contentPadding = listPadding,
        ) {
            items(state.messages.value, key = { it.id }) { msg ->
                MessageRow(
                    message = msg,
                    isStreaming = state.isStreaming.value,
                    canRetry =
                        !state.isStreaming.value && state.messages.value.lastOrNull()?.id == msg.id,
                    isSeen = state.messages.value.lastOrNull()?.id != msg.id,
                    onRetry = {
                        haptics.perform(HapticType.Light)
                        stickToBottom.jumpToBottom(animate = false)
                        state.retry(msg.id)
                    },
                    onCopy = { context.copyToClipboard(msg.text.peek()) },
                    onOpenSettings = onOpenSettings,
                    onOpenImage = onOpenImage,
                )
            }
        }

        if (isEmpty.value) {
            EmptyConversationPrompt(
                settings = settings,
                keys = keys,
                onOpenSettings = onOpenSettings,
            )
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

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
                Modifier.fillMaxWidth().onSizeChanged { _, height ->
                    composerHeightPx.value = height
                }
            ) {
                ChatComposerBar(
                    composer = composer,
                    isStreaming = state.isStreaming.value,
                    onSend = ::submitComposer,
                    onStop = {
                        haptics.perform(HapticType.Medium)
                        state.stop()
                    },
                )
            }
        }

        // Floating glass top chrome. A fresh, empty chat shows only the way out (threads, media).
        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Threads and the title share one pill (the menu belongs to the title); it takes what's
            // left and no more, so the buttons stay at the edge. A fresh chat has no title yet.
            Box(Modifier.weight(1f)) {
                if (isEmpty.value) {
                    GlassIconButton(
                        symbol = Symbols.Rounded.Menu,
                        contentDescription = "Threads",
                        onClick = onOpenThreads,
                    )
                } else {
                    GlassActionPill(
                        symbol = Symbols.Rounded.Menu,
                        contentDescription = "Threads",
                        title = headerTitle.value,
                        onClick = onOpenThreads,
                    )
                }
            }
            if (!isEmpty.value) {
                GlassIconButton(
                    symbol = Symbols.Rounded.Add,
                    contentDescription = "New chat",
                    onClick = {
                        state.startNew()
                        composer.setText("")
                    },
                )
            }
            GlassIconButton(
                symbol = Symbols.Rounded.PhotoLibrary,
                contentDescription = "Media",
                onClick = onOpenMedia,
            )
        }
    }
}

/** A fresh chat: one greeting, and a way to the key when there isn't one yet. */
@Ui
private fun EmptyConversationPrompt(
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once onOpenSettings: () -> Unit,
) {
    Box(Modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 300.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "What can I help with?",
                style = Lens.typography.title2.copy(textAlign = TextAlign.Center),
                color = Lens.colors.foreground,
            )
            if (settings.backend.value == BackendMode.OpenRouter && !keys.openRouter.hasKey.value) {
                Text(
                    text = "Add your OpenRouter key to start.",
                    style = Lens.typography.subheadline.copy(textAlign = TextAlign.Center),
                    color = Lens.colors.mutedForeground,
                )
                Button(
                    onClick = onOpenSettings,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                ) {
                    Text("Open Settings")
                }
            }
        }
    }
}
