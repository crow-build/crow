package crow.raven.ravens

import android.text.format.DateFormat
import crow.agent.AgentProfile
import crow.lens.AlertDialog
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SearchField
import crow.lens.SwipeToDismissRow
import crow.raven.chrome.BottomEdge
import crow.raven.chrome.FloatingGlassTitlePill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.TopEdge
import crow.raven.chrome.pageMargins
import crow.raven.conversation.ConversationState
import crow.raven.data.Conversation
import crow.raven.data.MessageHit
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Person
import crow.symbols.rounded.Settings
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.GlassGroup
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.Spacer
import crow.ui.SwipeToDismissState
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.combinedClickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.plus
import crow.ui.shimmer
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.windowInsets
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Page 0 (`RAVEN.md` §3): the person's ravens, the primary first, each with its last message, when
 * that was, and whether it's working or waiting for them; tap one to open its conversation, its
 * pencil to edit it. While there's only the primary, a few ready-made ravens show what else they
 * can do. Below: About you (`USER.md`) and the chats from before ravens, which can still be read,
 * continued and deleted. The button at the bottom makes a new raven.
 */
@Ui
internal fun RavensScreen(
    @Once ravens: Ravens,
    @Once state: ConversationState,
    @Once replies: RavenReplies? = null,
    @Once onOpenRaven: (String) -> Unit,
    @Once onEditRaven: (String) -> Unit,
    @Once onNewRaven: (RavenStarter?) -> Unit,
    @Once onAboutYou: () -> Unit,
    @Once onOpenConversation: (String) -> Unit,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenHit: (MessageHit) -> Unit = {},
    @Once searchWork: CoroutineContext = Dispatchers.Default,
) {
    val query = TextState("")
    val searching = signal(false)
    val looking = derived { searching.value && query.text.isNotBlank() }
    fun stopSearching() {
        query.setText("")
        searching.value = false
    }
    onBack(enabled = { searching.value }) { stopSearching() }
    val pendingDelete = signal<Conversation?>(null)
    val use24Hour = DateFormat.is24HourFormat(appContext())

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        val listPadding =
            windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                pageMargins() +
                PaddingValues(top = 72.dp, bottom = 104.dp)
        if (looking.value) {
            SearchResults(
                query = derived { query.text },
                ravens = ravens,
                state = state,
                use24Hour = use24Hour,
                onOpenRaven = onOpenRaven,
                onOpenHit = onOpenHit,
                work = searchWork,
            )
        } else
            LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = listPadding) {
                items(ravens.list.value, key = { it.id }) { raven ->
                    val conversationId = Ravens.conversationId(raven.id)
                    val conversation by {
                        state.conversations.value.firstOrNull { it.id == conversationId }
                    }
                    RavenRow(
                        raven = raven,
                        showPrimary = ravens.list.value.size > 1,
                        preview = conversation?.lastPreview.orEmpty(),
                        moment =
                            conversation
                                ?.takeIf { it.lastPreview.isNotEmpty() }
                                ?.let {
                                    messageMoment(
                                        it.updatedAtMs,
                                        System.currentTimeMillis(),
                                        use24Hour,
                                    )
                                }
                                .orEmpty(),
                        activity = ravenActivity(replies, conversationId),
                        onClick = { onOpenRaven(raven.id) },
                        onEdit = { onEditRaven(raven.id) },
                    )
                }
                if (ravens.list.value.size == 1) {
                    item(key = "starters") { StarterSection(onPick = onNewRaven) }
                }
                item(key = "about-you") {
                    ListGroup(Modifier.padding(top = 12.dp)) {
                        ListRow(
                            title = "About you",
                            subtitle = "What every raven knows about you",
                            leading = {
                                Icon(
                                    symbol = Symbols.Rounded.Person,
                                    size = 22.dp,
                                    tint = Lens.colors.secondaryLabel,
                                    contentDescription = null,
                                )
                            },
                            onClick = onAboutYou,
                            divider = false,
                        )
                    }
                }
                val earlier = state.conversations.value.filter { Ravens.ravenIdOf(it.id) == null }
                if (earlier.isNotEmpty()) {
                    item(key = "earlier-header") { SectionTitle("Earlier chats") }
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

        BottomEdge(Modifier.align(Alignment.BottomCenter), height = { 24.dp })
        TopEdge(Modifier.align(Alignment.TopCenter))

        // The search button grows into the field, over the title and Settings.
        GlassGroup(
            style = { Lens.glass.chrome },
            modifier =
                Modifier.fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            spacing = 0.dp,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!searching.value) {
                    FloatingGlassTitlePill(title = "Ravens")
                    Spacer(Modifier.weight(1f))
                }
                SearchField(
                    state = query,
                    placeholder = "Search chats",
                    expandFrom = "search",
                    expanded = searching,
                )
                if (!searching.value) {
                    GlassIconButton(
                        symbol = Symbols.Rounded.Settings,
                        contentDescription = "Settings",
                        onClick = onOpenSettings,
                    )
                }
            }
        }

        if (!searching.value)
            Button(
                onClick = { onNewRaven(null) },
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

/** What a raven is doing while the person looks at the list. */
internal enum class RavenActivity {
    Idle,
    Working,

    /** It stopped to ask the person something. */
    Waiting,
}

/** Tracked: what the raven behind [conversationId] is doing now. */
private fun ravenActivity(replies: RavenReplies?, conversationId: String): RavenActivity =
    when {
        replies == null || !replies.isRunning(conversationId).value -> RavenActivity.Idle
        replies.activeMessage(conversationId)?.approval?.value != null -> RavenActivity.Waiting
        else -> RavenActivity.Working
    }

/** One raven: its face, name, last message and when that was, or what it's doing right now. */
@Ui
private fun RavenRow(
    raven: AgentProfile,
    showPrimary: Boolean,
    preview: String,
    moment: String,
    activity: RavenActivity,
    @Once onClick: () -> Unit,
    @Once onEdit: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(ContinuousCornerShape(LensRadius.lg))
            .clickable(onClick = onClick)
            .padding(start = 10.dp, top = 12.dp, bottom = 12.dp, end = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RavenAvatar(identity = raven.identity, sizeDp = 54f)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The name comes first: with large text the badge goes under it, not into it.
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        raven.identity.name,
                        style = Lens.typography.headline,
                        color = Lens.colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (raven.primary && showPrimary) {
                        Badge(text = "Primary", variant = BadgeVariant.Secondary)
                    }
                }
                if (moment.isNotEmpty()) {
                    Text(
                        moment,
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
            when (activity) {
                RavenActivity.Idle ->
                    Text(
                        preview.ifEmpty { "Say hello" },
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                RavenActivity.Working ->
                    Text(
                        "Working on it",
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                        modifier = Modifier.shimmer(),
                    )
                RavenActivity.Waiting ->
                    Text(
                        "Needs your answer",
                        style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                        color = Lens.colors.accent,
                    )
            }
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
                tint = Lens.colors.tertiaryLabel,
                contentDescription = null,
            )
        }
    }
}

@Ui
internal fun SectionTitle(@Once text: String) {
    Text(
        text,
        style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
        color = Lens.colors.mutedForeground,
        modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 20.dp, bottom = 8.dp),
    )
}

/** Shown while there's one raven: that there can be more, and what for. */
@Ui
private fun StarterSection(@Once onPick: (RavenStarter) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SectionTitle("Add one for a job")
        Starters(onPick = onPick)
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
    val cardShape = ContinuousCornerShape(LensRadius.lg)

    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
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
