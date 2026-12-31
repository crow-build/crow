package crow.raven.ravens

import crow.agent.AgentIdentity
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.Lens
import crow.lens.LensMotion
import crow.lens.LensRadius
import crow.motion.animateFloat
import crow.raven.chrome.BottomEdge
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Capitalization
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextField
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.horizontalScroll
import crow.ui.imePadding
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.widthIn

/** Room under a scrolling form for its [PinnedAction]. */
internal val PINNED_ACTION_SPACE = 104.dp

/**
 * A form's main action, pinned above the navigation bar and the keyboard so it's always in reach;
 * the form dissolves under it. Place it at the bottom of the screen's `Box`.
 */
@Ui
internal fun PinnedAction(
    text: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        BottomEdge(height = { PINNED_ACTION_SPACE })
        // Its own page-colored ground, so the form doesn't show through a disabled button's fade.
        Box(
            Modifier.navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .widthIn(max = FORM_WIDTH)
                .fillMaxWidth()
                .background(Lens.colors.groupedBackground, RoundedCornerShape(LensRadius.lg))
        ) {
            Button(
                onClick = onClick,
                size = ButtonSize.Lg,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text, style = Lens.typography.headline)
            }
        }
    }
}

/** How wide a form gets on a tablet or an unfolded phone. */
internal val FORM_WIDTH = 480.dp

/** A name written large in the middle of the page, under the face it belongs to. */
@Ui
internal fun NameField(
    @Once state: TextState,
    @Once placeholder: String,
    @Once label: String,
    @Once modifier: Modifier = Modifier,
    @Once onDone: (() -> Unit)? = null,
) {
    val style = Lens.typography.title1.copy(textAlign = TextAlign.Center)
    TextField(
        state = state,
        modifier = modifier.fillMaxWidth().padding(vertical = 8.dp).contentDescription(label),
        style = style,
        keyboardOptions =
            KeyboardOptions(capitalization = Capitalization.Words, imeAction = ImeAction.Done),
        onImeAction =
            if (onDone == null) null
            else {
                {
                    onDone()
                    true
                }
            },
        placeholder = {
            Text(
                placeholder,
                style = style,
                color = Lens.colors.tertiaryLabel,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

/**
 * Picks a raven's [color] and [avatar] (its face): the faces are quiet until chosen, and the chosen
 * one wears the color.
 */
@Ui
internal fun LookPicker(
    @Once avatar: Signal<String>,
    @Once color: Signal<Int>,
    @Once modifier: Modifier = Modifier,
) {
    val haptics = hapticFeedback()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for ((argb, name) in RAVEN_COLORS) {
                ColorChoice(
                    argb = argb,
                    name = name,
                    selected = color.value == argb,
                    onSelect = {
                        haptics.perform(HapticType.Selection)
                        color.value = argb
                    },
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (row in RAVEN_FACES.chunked(FACES_PER_ROW)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (face in row) {
                        FaceChoice(
                            face = face,
                            selected = avatar.value == face.emoji,
                            color = color.value,
                            onSelect = {
                                haptics.perform(HapticType.Selection)
                                avatar.value = face.emoji
                            },
                        )
                    }
                }
            }
        }
    }
}

private const val FACES_PER_ROW = 6

/** One color: an orb, ringed when [selected]. */
@Ui
private fun ColorChoice(
    @Once argb: Int,
    @Once name: String,
    selected: Boolean,
    @Once onSelect: () -> Unit,
) {
    val chosen = animateFloat(LensMotion.snappy) { if (selected) 1f else 0f }
    Box(
        Modifier.size(36.dp)
            .minimumTouchTarget()
            .clickable(onClick = onSelect)
            .semantics { this.selected = selected }
            .contentDescription(name),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(36.dp)
                .graphicsLayer {
                    alpha = chosen.value
                    scaleX = 0.8f + 0.2f * chosen.value
                    scaleY = 0.8f + 0.2f * chosen.value
                }
                .border(2.dp, Lens.colors.foreground, CircleShape)
        )
        Box(
            Modifier.size(28.dp)
                .graphicsLayer {
                    val scale = 1f - 0.08f * chosen.value
                    scaleX = scale
                    scaleY = scale
                }
                .orb { argb }
        )
    }
}

/** One face: a quiet symbol that becomes the raven's orb, in its [color], when [selected]. */
@Ui
private fun FaceChoice(
    @Once face: RavenFace,
    selected: Boolean,
    color: Int,
    @Once onSelect: () -> Unit,
) {
    val chosen = animateFloat(LensMotion.bouncy) { if (selected) 1f else 0f }
    Box(
        Modifier.size(46.dp)
            .minimumTouchTarget()
            .background(Lens.colors.muted, CircleShape)
            .clickable(onClick = onSelect)
            .semantics { this.selected = selected }
            .contentDescription(face.name),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(46.dp)
                .graphicsLayer {
                    alpha = chosen.value.coerceIn(0f, 1f)
                    scaleX = 0.7f + 0.3f * chosen.value
                    scaleY = 0.7f + 0.3f * chosen.value
                }
                .orb { color }
        )
        Icon(
            symbol = face.symbol,
            size = 24.dp,
            tint = if (selected) 0xFFFFFFFF.toInt() else Lens.colors.secondaryLabel,
            style = if (selected) SymbolStyle.Filled else SymbolStyle.Regular,
            contentDescription = null,
        )
    }
}

/** Ready-made ravens to start from, in a row that scrolls sideways. */
@Ui
internal fun Starters(@Once onPick: (RavenStarter) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .horizontalScroll(ScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (starter in RAVEN_STARTERS) {
            val shape = RoundedCornerShape(LensRadius.md)
            Row(
                Modifier.height(48.dp)
                    .background(Lens.colors.card, shape)
                    .border(1.dp, Lens.colors.border, shape)
                    .clickable { onPick(starter) }
                    .padding(start = 10.dp, end = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RavenAvatar(
                    identity = AgentIdentity(starter.name, starter.avatar, starter.color),
                    sizeDp = 28f,
                )
                Text(
                    starter.name,
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                    color = Lens.colors.foreground,
                )
            }
        }
    }
}
