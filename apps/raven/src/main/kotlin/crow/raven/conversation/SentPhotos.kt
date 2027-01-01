package crow.raven.conversation

import crow.lens.Lens
import crow.lens.LensRadius
import crow.raven.chrome.photoKey
import crow.raven.data.ImageSize
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.HideImage
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ContentScale
import crow.ui.ContinuousCornerShape
import crow.ui.FlowRow
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.semantics
import crow.ui.sharedElement
import crow.ui.size
import crow.ui.widthIn
import java.io.File

/**
 * The pictures sent with a message, above its bubble: one at its own shape, several as squares two
 * to a row. Tapping one opens it full screen. A picture whose file is gone (deleted from the
 * raven's workspace) keeps its place, so the conversation still makes sense.
 */
@Ui
internal fun SentPhotos(@Once files: List<File>, @Once onOpen: (File) -> Unit) {
    val single = files.size == 1
    FlowRow(
        Modifier.widthIn(max = TILE * 2 + GAP),
        horizontalArrangement = Arrangement.spacedBy(GAP, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(GAP),
    ) {
        For(files, key = { it.path }) { file ->
            // Several are told apart by their place: a screen reader hears nothing else of them.
            val place = if (single) "" else " ${files.indexOf(file) + 1} of ${files.size}"
            val size = if (single) singleSize(file) else TILE to TILE
            val shape = Modifier.size(size.first, size.second)
            if (file.exists()) {
                Image(
                    source = file,
                    contentDescription = "Photo$place you sent",
                    modifier =
                        shape
                            .sharedElement(photoKey(file))
                            .clip(PhotoShape)
                            .background(Lens.colors.secondaryBackground)
                            .clickable { onOpen(file) },
                    contentScale = ContentScale.Crop,
                )
            } else {
                Box(
                    shape.background(Lens.colors.secondaryBackground, PhotoShape).semantics {
                        contentDescription = "Photo$place deleted"
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        symbol = Symbols.Rounded.HideImage,
                        size = 24.dp,
                        tint = Lens.colors.tertiaryLabel,
                        contentDescription = null,
                    )
                }
            }
        }
    }
}

/** A lone picture's size: its own shape, within limits so a panorama or a long screenshot fits. */
private fun singleSize(file: File): Pair<crow.ui.Dp, crow.ui.Dp> {
    val (w, h) = ImageSize.of(file) ?: (1 to 1)
    val ratio = (w.toFloat() / h).coerceIn(0.62f, 1.8f)
    return if (ratio >= 1f) WIDEST to WIDEST / ratio else TALLEST * ratio to TALLEST
}

private val TILE = 116.dp
private val GAP = 4.dp
private val WIDEST = 236.dp
private val TALLEST = 280.dp
private val PhotoShape = ContinuousCornerShape(LensRadius.md)
