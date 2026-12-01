package crow.raven.threads

import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SwipeToDismissRow
import crow.raven.chrome.FloatingGlassTitlePill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.StatusBarGlass
import crow.raven.conversation.ConversationState
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.Conversation
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Forum
import crow.symbols.rounded.Settings
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SwipeToDismissState
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.combinedClickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.plus
import crow.ui.statusBarsPadding
import crow.ui.windowInsets

/**
 * Home screen listing saved conversations newest first, with a floating glass top bar,
 * swipe-to-delete and long-press-to-delete, and quick access to new chats and Settings.
 */
@Ui
internal fun ThreadsScreen(
    @Once state: ConversationState,
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once onNewChat: () -> Unit,
    @Once onOpenConversation: (String) -> Unit,
    @Once onOpenSettings: () -> Unit,
) {
    val pendingDelete = signal<Conversation?>(null)

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        // Runs under the status and navigation bars; the padding keeps rows clear of the top chrome
        // and of the new-thread button at the bottom.
        val listPadding =
            windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                PaddingValues(start = 16.dp, top = 68.dp, end = 16.dp, bottom = 96.dp)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = listPadding,
        ) {
            items(state.conversations.value, key = { it.id }) { conversation ->
                ConversationListItem(
                    conversation = conversation,
                    onClick = { onOpenConversation(conversation.id) },
                    onDeleteImmediate = { state.delete(conversation.id) },
                    onLongPressDelete = { pendingDelete.value = conversation },
                )
            }
            empty {
                EmptyConversationsView(
                    settings = settings,
                    keys = keys,
                    onOpenSettings = onOpenSettings,
                )
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        // Floating glass top chrome (no full-width solid/blurred bar background).
        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FloatingGlassTitlePill(title = "Raven")
            GlassIconButton(
                symbol = Symbols.Rounded.Settings,
                contentDescription = "Settings",
                onClick = onOpenSettings,
            )
        }

        // New thread: a floating action pinned to the bottom, within thumb reach.
        NewThreadButton(
            onClick = onNewChat,
            modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(20.dp),
        )

        AlertDialog(
            open = pendingDelete.value != null,
            onDismissRequest = { pendingDelete.value = null },
            title = "Delete chat?",
            message =
                "This removes \"${pendingDelete.value?.title.orEmpty()}\" and all of its messages from this device.",
            confirm = "Delete",
            onConfirm = {
                val target = pendingDelete.peek()
                pendingDelete.value = null
                if (target != null) state.delete(target.id)
            },
            dismiss = "Cancel",
            destructive = true,
        )
    }
}

@Ui
private fun ConversationListItem(
    conversation: Conversation,
    @Once onClick: () -> Unit,
    @Once onDeleteImmediate: () -> Unit,
    @Once onLongPressDelete: () -> Unit,
) {
    val swipeState = SwipeToDismissState()
    val cardShape = RoundedCornerShape(LensRadius.lg)

    Box(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        SwipeToDismissRow(
            state = swipeState,
            enableDismissFromStartToEnd = false,
            enableDismissFromEndToStart = true,
            dismissLabel = "Delete conversation",
            onDismissed = { onDeleteImmediate() },
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Lens.colors.card, cardShape)
                    .border(1.dp, Lens.colors.border, cardShape)
                    .combinedClickable(
                        onClick = onClick,
                        onLongClick = onLongPressDelete,
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = conversation.title,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (conversation.lastPreview.isNotEmpty()) {
                    Text(
                        text = conversation.lastPreview,
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Ui
private fun EmptyConversationsView(
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once onOpenSettings: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 64.dp),
        contentAlignment = Alignment.Center,
    ) {
        Empty(
            icon = Symbols.Rounded.Forum,
            title = "No threads yet",
            description = "Your conversations show up here, saved on this device.",
            actions = {
                if (
                    settings.backend.value == BackendMode.OpenRouter &&
                        !keys.openRouter.hasKey.value
                ) {
                    Button(
                        onClick = onOpenSettings,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Add API key")
                    }
                }
            },
        )
    }
}

/** The threads page's floating action: a prominent accent glass circle with a plus. */
@Ui
private fun NewThreadButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier.contentDescription("New thread"),
        variant = ButtonVariant.GlassProminent,
        size = ButtonSize.IconLg,
    ) {
        Icon(symbol = Symbols.Rounded.Add, size = 28.dp, contentDescription = null)
    }
}
