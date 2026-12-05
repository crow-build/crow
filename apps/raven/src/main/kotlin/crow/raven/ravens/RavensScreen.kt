package crow.raven.ravens

import crow.agent.AgentProfile
import crow.lens.AlertDialog
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SwipeToDismissRow
import crow.raven.chrome.FloatingGlassTitlePill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.StatusBarGlass
import crow.raven.conversation.ConversationState
import crow.raven.data.Conversation
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Person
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
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.plus
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.windowInsets

/**
 * Page 0 (`RAVEN.md` §3): the person's ravens, the primary first, each with its last message; tap
 * one to open its conversation, its pencil to edit it. Below: About you (`USER.md`) and the chats
 * from before ravens, which can still be read, continued and deleted. The button at the bottom
 * makes a new raven.
 */
@Ui
internal fun RavensScreen(
    @Once ravens: Ravens,
    @Once state: ConversationState,
    @Once onOpenRaven: (String) -> Unit,
    @Once onEditRaven: (String) -> Unit,
    @Once onNewRaven: () -> Unit,
    @Once onAboutYou: () -> Unit,
    @Once onOpenConversation: (String) -> Unit,
    @Once onOpenSettings: () -> Unit,
) {
    val pendingDelete = signal<Conversation?>(null)

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        val listPadding =
            windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                PaddingValues(start = 16.dp, top = 68.dp, end = 16.dp, bottom = 96.dp)
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = listPadding) {
            items(ravens.list.value, key = { it.id }) { raven ->
                RavenRow(
                    raven = raven,
                    preview =
                        state.conversations.value
                            .firstOrNull { it.id == Ravens.conversationId(raven.id) }
                            ?.lastPreview
                            .orEmpty(),
                    onClick = { onOpenRaven(raven.id) },
                    onEdit = { onEditRaven(raven.id) },
                )
            }
            item(key = "about-you") { AboutYouRow(onClick = onAboutYou) }
            val earlier = state.conversations.value.filter { Ravens.ravenIdOf(it.id) == null }
            if (earlier.isNotEmpty()) {
                item(key = "earlier-header") {
                    Text(
                        "EARLIER CHATS",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
                    )
                }
                items(earlier, key = { it.id }) { conversation ->
                    ConversationListItem(
                        conversation = conversation,
                        onClick = { onOpenConversation(conversation.id) },
                        onDeleteImmediate = { state.delete(conversation.id) },
                        onLongPressDelete = { pendingDelete.value = conversation },
                    )
                }
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FloatingGlassTitlePill(title = "Ravens")
            GlassIconButton(
                symbol = Symbols.Rounded.Settings,
                contentDescription = "Settings",
                onClick = onOpenSettings,
            )
        }

        Button(
            onClick = onNewRaven,
            modifier =
                Modifier.align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(20.dp)
                    .contentDescription("New raven"),
            variant = ButtonVariant.GlassProminent,
            size = ButtonSize.IconLg,
        ) {
            Icon(symbol = Symbols.Rounded.Add, size = 28.dp, contentDescription = null)
        }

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

/** One raven: its face, name (with a Primary badge), last message, and an edit button. */
@Ui
private fun RavenRow(
    raven: AgentProfile,
    preview: String,
    @Once onClick: () -> Unit,
    @Once onEdit: () -> Unit,
) {
    val shape = RoundedCornerShape(LensRadius.lg)
    Row(
        Modifier.fillMaxWidth()
            .padding(bottom = 10.dp)
            .background(Lens.colors.card, shape)
            .border(1.dp, Lens.colors.border, shape)
            .clickable(onClick = onClick)
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RavenAvatar(identity = raven.identity)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    raven.identity.name,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (raven.primary) Badge(text = "Primary", variant = BadgeVariant.Secondary)
            }
            Text(
                preview.ifEmpty { "No messages yet" },
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Button(
            onClick = onEdit,
            modifier = Modifier.contentDescription("Edit ${raven.identity.name}"),
            variant = ButtonVariant.Ghost,
            size = ButtonSize.Icon,
        ) {
            Icon(
                symbol = Symbols.Rounded.Edit,
                size = 20.dp,
                tint = Lens.colors.mutedForeground,
                contentDescription = null,
            )
        }
    }
}

/** The way to `USER.md`. */
@Ui
private fun AboutYouRow(@Once onClick: () -> Unit) {
    val shape = RoundedCornerShape(LensRadius.lg)
    Row(
        Modifier.fillMaxWidth()
            .padding(top = 6.dp, bottom = 10.dp)
            .background(Lens.colors.card, shape)
            .border(1.dp, Lens.colors.border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(symbol = Symbols.Rounded.Person, size = 22.dp, contentDescription = null)
        Column(Modifier.weight(1f)) {
            Text("About you", style = Lens.typography.headline, color = Lens.colors.foreground)
            Text(
                "What every raven knows about you",
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
            )
        }
        Icon(
            symbol = Symbols.Rounded.ChevronRight,
            size = 20.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
    }
}

/** A chat from before ravens: swipe or long-press to delete. */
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
                    .combinedClickable(onClick = onClick, onLongClick = onLongPressDelete)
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
