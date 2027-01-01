package crow.raven.conversation

import crow.lens.ActivityIndicator
import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.ContentScale
import crow.ui.ContinuousCornerShape
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.widthIn

private val ShareChipShape = ContinuousCornerShape(LensRadius.xs)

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
 * A picture waiting above the composer (`SHARE-TARGETS.md` §7): the picture itself, with a round
 * `×` on its corner that takes it off again and deletes the workspace copy.
 */
@Ui
internal fun ShareImageChip(
    @Once image: AttachedSharedImage,
    @Once onDismiss: () -> Unit,
) {
    val label = image.displayName?.takeIf { it.isNotBlank() } ?: "Photo"
    Box(
        Modifier.size(PhotoTileSize).semantics {
            contentDescription = "Attached shared image: $label"
        }
    ) {
        Image(
            source = image.file,
            contentDescription = null,
            modifier =
                Modifier.fillMaxSize()
                    .clip(PhotoTileShape)
                    .background(Lens.colors.secondaryBackground)
                    .border(1.dp, Lens.colors.border, PhotoTileShape),
            contentScale = ContentScale.Crop,
        )
        ButtonBase(
            onClick = onDismiss,
            modifier =
                Modifier.align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(22.dp)
                    .minimumTouchTarget()
                    .contentDescription("Remove shared image $label"),
            style =
                style {
                    shape(CircleShape)
                    background { Lens.colors.foreground }
                },
        ) {
            Icon(
                symbol = Symbols.Rounded.Close,
                size = 14.dp,
                tint = Lens.colors.background,
                contentDescription = null,
            )
        }
    }
}

/** The place of a picked photo while its copy is made. */
@Ui
internal fun PreparingPhotoTile() {
    Box(
        Modifier.size(PhotoTileSize)
            .background(Lens.colors.secondaryBackground, PhotoTileShape)
            .border(1.dp, Lens.colors.border, PhotoTileShape)
            .semantics { contentDescription = "Adding photo" },
        contentAlignment = Alignment.Center,
    ) {
        ActivityIndicator()
    }
}

private val PhotoTileSize = 72.dp
private val PhotoTileShape = ContinuousCornerShape(LensRadius.sm)
