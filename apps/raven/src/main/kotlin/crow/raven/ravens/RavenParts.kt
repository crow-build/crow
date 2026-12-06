package crow.raven.ravens

import crow.agent.AgentIdentity
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListTextField
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.imePadding
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size

/** Room under a scrolling form for its [PinnedAction]. */
internal val PINNED_ACTION_SPACE = 96.dp

/**
 * A form's main action, pinned above the navigation bar and the keyboard so it's always in reach
 * (place it at the bottom of the screen's `Box`).
 */
@Ui
internal fun PinnedAction(
    text: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Button(onClick = onClick, size = ButtonSize.Lg, modifier = Modifier.fillMaxWidth()) {
            Text(text)
        }
    }
}

/** A raven's face: its avatar on a circle of its color, [sizeDp] across. */
@Ui
internal fun RavenAvatar(
    identity: AgentIdentity,
    @Once sizeDp: Float = 44f,
    @Once modifier: Modifier = Modifier,
) {
    Box(
        modifier.size(sizeDp.dp).background(identity.color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(identity.avatar, style = TextStyle(fontSizeSp = sizeDp * 0.5f))
    }
}

/**
 * The identity fields shared by onboarding and the editor: the raven's [name], and its [avatar] and
 * [color] from [Ravens.AVATARS] and [Ravens.COLORS].
 */
@Ui
internal fun IdentityFields(
    @Once name: TextState,
    @Once avatar: Signal<String>,
    @Once color: Signal<Int>,
) {
    ListGroup(header = "NAME") {
        ListTextField(label = "Name", state = name, placeholder = "e.g. Shopping", divider = false)
    }
    ListGroup(header = "LOOK") {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (choice in Ravens.AVATARS) {
                    Choice(
                        selected = avatar.value == choice,
                        label = "Avatar $choice",
                        background = Lens.colors.muted,
                        onSelect = { avatar.value = choice },
                    ) {
                        Text(choice, style = TextStyle(fontSizeSp = 20f))
                    }
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((index, choice) in Ravens.COLORS.withIndex()) {
                    Choice(
                        selected = color.value == choice,
                        label = "Color ${index + 1}",
                        background = choice,
                        onSelect = { color.value = choice },
                    ) {}
                }
            }
        }
    }
}

/** One avatar or color choice: a circle, ringed when [selected]. */
@Ui
private fun Choice(
    selected: Boolean,
    @Once label: String,
    @Once background: Int,
    @Once onSelect: () -> Unit,
    content: @Ui () -> Unit,
) {
    Box(
        Modifier.size(44.dp)
            .minimumTouchTarget()
            .border(2.dp, if (selected) Lens.colors.foreground else 0x00000000, CircleShape)
            .padding(4.dp)
            .background(background, CircleShape)
            .clickable(onClick = onSelect)
            .semantics { this.selected = selected }
            .contentDescription(label),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
