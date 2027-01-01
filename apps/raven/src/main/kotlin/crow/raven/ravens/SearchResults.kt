package crow.raven.ravens

import crow.agent.AgentProfile
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.raven.chrome.pageMargins
import crow.raven.conversation.ConversationState
import crow.raven.data.MessageHit
import crow.raven.data.MessageSearch
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Forum
import crow.symbols.rounded.SearchOff
import crow.ui.Alignment
import crow.ui.AnnotatedText
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.SpanStyle
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.WindowInsetsType
import crow.ui.background
import crow.ui.buildAnnotatedText
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.plus
import crow.ui.size
import crow.ui.weight
import crow.ui.windowInsets
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the last finished search looked for and found. */
private data class Found(val query: String, val hits: List<MessageHit>)

/**
 * What [query] finds: ravens by name, then what was said to and by all of them, newest first. The
 * messages are read on [work], so typing stays smooth with years of chats.
 */
@Ui
internal fun SearchResults(
    @Once query: Read<String>,
    @Once ravens: Ravens,
    @Once state: ConversationState,
    @Once use24Hour: Boolean,
    @Once onOpenRaven: (String) -> Unit,
    @Once onOpenHit: (MessageHit) -> Unit,
    @Once work: CoroutineContext = Dispatchers.Default,
) {
    val scope = currentCoroutineScope()
    val found = signal(Found("", emptyList()))
    effect({ query.value to state.allMessages.value }) { (text, messages), _ ->
        val job = scope.launch {
            val hits = withContext(work) { MessageSearch.search(text, messages) }
            found.value = Found(text, hits)
        }
        onCleanup { job.cancel() }
    }
    val byName by {
        val words = MessageSearch.words(query.value)
        ravens.list.value.filter { raven ->
            words.all { raven.identity.name.contains(it, ignoreCase = true) }
        }
    }
    val nothing by {
        byName.isEmpty() && found.value.hits.isEmpty() && found.value.query == query.value
    }
    val padding =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime) +
            pageMargins() +
            PaddingValues(top = 72.dp, bottom = 24.dp)

    Box(Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
            if (byName.isNotEmpty()) {
                item(key = "ravens") { SectionTitle("Ravens") }
                items(byName, key = { "raven-${it.id}" }) { raven ->
                    ResultRow(
                        raven = raven,
                        title = raven.identity.name,
                        moment = "",
                        line = AnnotatedText.Empty,
                        onClick = { onOpenRaven(raven.id) },
                    )
                }
            }
            if (found.value.hits.isNotEmpty()) {
                item(key = "messages") { SectionTitle("Messages") }
                items(found.value.hits, key = { it.messageId }) { hit ->
                    val raven = Ravens.ravenIdOf(hit.conversationId)?.let(ravens::byId)
                    ResultRow(
                        raven = raven,
                        title = raven?.identity?.name ?: state.titleOf(hit.conversationId),
                        moment =
                            messageMoment(hit.createdAtMs, System.currentTimeMillis(), use24Hour),
                        line = snippetText(hit, Lens.colors.foreground),
                        onClick = { onOpenHit(hit) },
                    )
                }
            }
        }
        if (nothing) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Empty(
                    icon = Symbols.Rounded.SearchOff,
                    title = "No results",
                    description = "Nothing in your chats has \"${query.value.trim()}\".",
                )
            }
        }
    }
}

/** [hit]'s snippet with the words that matched in [strong], and who said it when that was you. */
private fun snippetText(hit: MessageHit, strong: Int): AnnotatedText = buildAnnotatedText {
    if (hit.fromPerson) append("You: ")
    var at = 0
    for (match in hit.matches) {
        append(hit.snippet.substring(at, match.first))
        withStyle(SpanStyle(color = strong, fontWeight = FontWeight.SemiBold)) {
            append(hit.snippet.substring(match.first, match.last + 1))
        }
        at = match.last + 1
    }
    append(hit.snippet.substring(at))
}

@Ui
private fun ResultRow(
    raven: AgentProfile?,
    title: String,
    moment: String,
    line: AnnotatedText,
    @Once onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(ContinuousCornerShape(LensRadius.lg))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (raven != null) {
            RavenAvatar(identity = raven.identity, sizeDp = 40f)
        } else {
            // A chat from before ravens.
            Box(
                Modifier.size(40.dp).background(Lens.colors.muted, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    symbol = Symbols.Rounded.Forum,
                    size = 20.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (moment.isNotEmpty()) {
                    Text(
                        moment,
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
            if (line.text.isNotEmpty()) {
                Text(
                    line,
                    style = Lens.typography.subheadline,
                    color = Lens.colors.mutedForeground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
