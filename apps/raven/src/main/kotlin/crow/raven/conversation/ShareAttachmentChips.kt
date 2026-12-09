package crow.raven.conversation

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
import crow.ui.ContentScale
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.widthIn

private val ShareChipShape = RoundedCornerShape(LensRadius.xs)

/**
 * Dismissible `Shared · <host> [×]` or `Shared text [×]` chip rendered above the composer for
 * untrusted shared text/URLs (`SHARE-TARGETS.md` §7).
 */
@Ui
internal fun ShareTextChip(
    label: String,
    @Once onDismiss: () -> Unit,
) {
    Row(
        Modifier.background(Lens.colors.secondaryBackground, ShareChipShape)
            .border(1.dp, Lens.colors.border, ShareChipShape)
            .semantics {
                contentDescription = "Attached shared content: $label"
            }
            .padding(start = 10.dp, top = 0.dp, end = 2.dp, bottom = 0.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.widthIn(max = 220.dp),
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
                    .contentDescription("Remove shared content"),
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

/**
 * Dismissible thumbnail chip rendered above the composer for one staged untrusted shared image
 * (`SHARE-TARGETS.md` §7). Tapping `×` deletes the staged workspace file.
 */
@Ui
internal fun ShareImageChip(
    @Once image: AttachedSharedImage,
    @Once onDismiss: () -> Unit,
) {
    val label = image.displayName?.takeIf { it.isNotBlank() } ?: "Shared image"
    Row(
        Modifier.background(Lens.colors.secondaryBackground, ShareChipShape)
            .border(1.dp, Lens.colors.border, ShareChipShape)
            .semantics {
                contentDescription = "Attached shared image: $label"
            }
            .padding(start = 4.dp, top = 4.dp, end = 2.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            source = image.file,
            contentDescription = null,
            modifier = Modifier.size(32.dp).clip(ShareChipShape),
            contentScale = ContentScale.Crop,
        )
        Text(
            text = label,
            modifier = Modifier.widthIn(max = 120.dp),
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
                    .contentDescription("Remove shared image $label"),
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
