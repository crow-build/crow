package crow.raven.conversation

import crow.agent.InboxEvent
import crow.agent.Provenance
import crow.agent.android.FilteredScreenSnapshot
import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.ContinuousCornerShape
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.background
import crow.ui.border
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size

/**
 * Dismissible screen-context snapshot waiting above the primary raven's composer (`RAVEN-R8.md`
 * §4.3).
 *
 * Consumed once from `AndroidAssistantRelay`; tapping Send pairs [toExternalEvent] with the
 * person's `InboxEvent.UserMessage` in the same run and clears the chip, while tapping `×` drops it
 * so the next prompt stays `Provenance.Trusted`.
 */
public data class AttachedScreenContext(
    /** Single-use assistant invocation token (`"screen:<token>"` event id). */
    public val token: String,
    /** Conversation this attachment belongs to (always the primary raven's conversation). */
    public val conversationId: String,
    /** Redacted screen snapshot consumed from [crow.agent.android.AndroidAssistantRelay]. */
    public val snapshot: FilteredScreenSnapshot,
) {
    /** Display label rendered on the composer chip (`"Screen · <AppName>"`). */
    public val chipLabel: String
        get() = "Screen · ${snapshot.appLabel.ifBlank { snapshot.packageName }}"

    /** Builds the untrusted [InboxEvent.ExternalEvent] sent alongside the person's message. */
    public fun toExternalEvent(createdAtMillis: Long): InboxEvent.ExternalEvent =
        InboxEvent.ExternalEvent(
            id = "screen:$token",
            source = snapshot.taintSource,
            text = formatScreenSnapshot(snapshot),
            provenance = Provenance.Untrusted,
            createdAtMillis = createdAtMillis,
            hiddenItems = snapshot.hiddenItems,
        )
}

/**
 * One-shot request to show message [messageId] with the first of [find] that it reads selected: a
 * search result being opened. Not a data class, so opening the same result again counts as new.
 */
internal class MessageFocusRequest(val messageId: String, val find: List<String>)

/**
 * One-shot focus request telling `ConversationScreen` to focus the composer `TextField` when opened
 * via `raven://assistant[?token=<id>]` (`RAVEN-R8.md` §4.2).
 */
public data class ComposerFocusRequest(
    public val conversationId: String,
    /** Monotonic token so repeated assistant invocations re-focus cleanly. */
    public val sequence: Long,
)

/**
 * Formats [snapshot] into the untrusted outside-text body attached to the run: app label, sanitized
 * URL if present, and already-redacted visible screen text (`RAVEN-R8.md` §4.3).
 */
internal fun formatScreenSnapshot(snapshot: FilteredScreenSnapshot): String = buildString {
    val app = snapshot.appLabel.ifBlank { snapshot.packageName }
    append("App: ")
    append(app)
    val url = snapshot.webUri?.trim()?.takeIf { it.isNotEmpty() }
    if (url != null) {
        append("\nURL: ")
        append(url)
    }
    val body = snapshot.text.trim()
    if (body.isNotEmpty()) {
        append("\n\n")
        append(body)
    }
}

private val ScreenChipShape = ContinuousCornerShape(LensRadius.xs)

/**
 * Dismissible `Screen · <AppName> [×]` chip rendered above the composer when an assistant
 * invocation captured screen text (`RAVEN-R8.md` §4.3).
 *
 * Uses rounded corners (`LensRadius.xs`, matching `TimerWakePill`, never pill ends) for the chip
 * and a circular 48 dp-minimum-touch-target icon button for `×`.
 */
@Ui
internal fun ScreenAttachmentChip(
    label: String,
    @Once onDismiss: () -> Unit,
) {
    Row(
        Modifier.background(Lens.colors.secondaryBackground, ScreenChipShape)
            .border(1.dp, Lens.colors.border, ScreenChipShape)
            .semantics {
                contentDescription = "Attached screen text: $label"
            }
            .padding(start = 10.dp, top = 0.dp, end = 2.dp, bottom = 0.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = Lens.typography.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = Lens.colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        ButtonBase(
            onClick = onDismiss,
            modifier =
                Modifier.size(32.dp)
                    .minimumTouchTarget()
                    .contentDescription("Remove attached screen text"),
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
