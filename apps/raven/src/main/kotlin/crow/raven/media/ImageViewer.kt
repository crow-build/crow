package crow.raven.media

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.imageKey
import crow.raven.data.MediaItem
import crow.raven.data.aspectRatio
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.symbols.rounded.OpenInNew
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.SystemBars
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.aspectRatio
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.sharedElement
import crow.ui.statusBarsPadding
import java.io.File

/**
 * A generated image full screen, on black like a photo viewer, with its prompt and **Open thread**,
 * which shows the message that made it (CHAT-V1.md §1, page 2). [item] is read when the viewer
 * opens (an image's record never changes); it's `null` if the image is gone, and the viewer then
 * just offers to close.
 */
@Ui
internal fun ImageViewer(
    @Once item: MediaItem?,
    @Once onClose: () -> Unit,
    @Once onOpenThread: (MediaItem) -> Unit,
) {
    // Light bar icons over black, whatever the app's theme; restored when the viewer closes.
    SystemBars(darkIcons = false)
    Box(Modifier.fillMaxSize().background(VIEWER_BACKGROUND)) {
        if (item != null && File(item.path).exists()) {
            // The image node is exactly the fitted picture, not the whole screen, so the flight
            // morphs between the thumbnail and the picture itself (no letterbox, no zoom jump).
            val ratio = item.aspectRatio()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Image(
                    source = File(item.path),
                    contentDescription = item.prompt,
                    modifier = Modifier.aspectRatio(ratio).sharedElement(imageKey(item)),
                    contentScale = ContentScale.Crop,
                    aspectRatio = ratio,
                )
            }
        }
        GlassIconButton(
            symbol = Symbols.Rounded.Close,
            contentDescription = "Close",
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp),
        )
        if (item != null) {
            Column(
                Modifier.fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = item.prompt,
                    style = Lens.typography.subheadline,
                    color = VIEWER_CAPTION,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Button(
                    onClick = { onOpenThread(item) },
                    variant = ButtonVariant.Glass,
                    size = ButtonSize.Md,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            symbol = Symbols.Rounded.OpenInNew,
                            size = 18.dp,
                            contentDescription = null,
                        )
                        Text(
                            "Open thread",
                            style = Lens.typography.headline.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}

private const val VIEWER_BACKGROUND: Int = 0xFF000000.toInt()
private const val VIEWER_CAPTION: Int = 0xCCFFFFFF.toInt()
