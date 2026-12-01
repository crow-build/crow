package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.background
import crow.ui.dp
import crow.ui.height
import crow.ui.size
import crow.ui.widthIn

/**
 * What a screen or section shows while it has nothing in it yet (shadcn's `Empty`): a soft circle
 * holding [icon], a short [title] and one muted [description], centered and kept narrow so it reads
 * as one thought. [actions] sit underneath, usually one small outline [Button] that gets the user
 * going; put the condition inside (`actions = { if (needsKey) Button(…) }`), since the slot itself
 * is fixed for the mount. Center it in the space it fills.
 */
@Ui
public fun Empty(
    @Once icon: Symbol,
    title: String,
    description: String,
    @Once modifier: Modifier = Modifier,
    actions: @Ui () -> Unit = {},
) {
    Column(
        modifier.widthIn(max = 280.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier.size(56.dp).background(Lens.colors.secondaryBackground, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    symbol = icon,
                    size = 26.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }
            Box(Modifier.height(4.dp))
            Text(
                text = title,
                style = Lens.typography.headline.copy(textAlign = TextAlign.Center),
                color = Lens.colors.foreground,
            )
            Text(
                text = description,
                style = Lens.typography.subheadline.copy(textAlign = TextAlign.Center),
                color = Lens.colors.mutedForeground,
            )
        }
        actions()
    }
}
