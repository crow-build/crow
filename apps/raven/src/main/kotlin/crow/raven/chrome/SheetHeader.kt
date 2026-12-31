package crow.raven.chrome

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensShape
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.Text
import crow.ui.WindowInsetsType
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.plus
import crow.ui.weight
import crow.ui.windowInsets

/**
 * The top of a sheet: its [title], a live [subtitle] under it when there is one, and a round button
 * that closes it.
 */
@Ui
internal fun SheetHeader(
    title: String,
    @Once onClose: () -> Unit,
    subtitle: String? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, top = 6.dp, end = 16.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Lens.typography.title2, color = Lens.colors.foreground)
            if (subtitle != null) {
                Text(
                    subtitle.orEmpty(),
                    style = Lens.typography.subheadline,
                    color = Lens.colors.mutedForeground,
                )
            }
        }
        // Neutral, not the accent's tint: closing is never what a sheet is for.
        Box(Modifier.background(Lens.colors.secondaryFill, LensShape.Capsule)) {
            Button(
                onClick = onClose,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.IconSm,
                modifier = Modifier.contentDescription("Close"),
            ) {
                Icon(
                    Symbols.Rounded.Close,
                    size = 20.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }
        }
    }
}

/** Padding for a list in an edge-to-edge sheet: its last row scrolls clear of the navigation bar. */
@Ui
internal fun sheetListPadding(): PaddingValues =
    windowInsets().asPaddingValues(WindowInsetsType.NavigationBars) + PaddingValues(bottom = 16.dp)
