package crow.raven.media

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.Toaster
import crow.lens.ToasterState
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.imageKey
import crow.raven.chrome.photoKey
import crow.raven.data.ImageSize
import crow.raven.data.MediaItem
import crow.raven.data.aspectRatio
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.onCleanup
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.symbols.rounded.Download
import crow.symbols.rounded.Share
import crow.system.canSaveImageToGallery
import crow.system.saveImageToGallery
import crow.system.shareFile
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Spacer
import crow.ui.SystemBars
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.appContext
import crow.ui.aspectRatio
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.sharedElement
import crow.ui.statusBarsPadding
import crow.ui.weight
import java.io.File
import kotlinx.coroutines.launch

/**
 * A generated image full screen with its prompt and **Show in chat**, which goes to the message that
 * made it (CHAT-V1.md §1, page 2). [item] is read when the viewer opens (an image's record never
 * changes); it's `null` if the image is gone, and the viewer then just offers to close.
 */
@Ui
internal fun ImageViewer(
    @Once item: MediaItem?,
    @Once onClose: () -> Unit,
    @Once onOpenThread: (MediaItem) -> Unit,
) {
    PictureViewer(
        file = item?.let { File(it.path) },
        ratio = item?.aspectRatio() ?: 1f,
        key = item?.let(::imageKey).orEmpty(),
        description = item?.prompt.orEmpty(),
        onClose = onClose,
        footer = {
            if (item != null) {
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
                    Text("Show in chat")
                }
            }
        },
    )
}

/** A photo the person sent, full screen. */
@Ui
internal fun PhotoViewer(@Once file: File, @Once onClose: () -> Unit) {
    val (w, h) = ImageSize.of(file) ?: (1 to 1)
    PictureViewer(
        file = file,
        ratio = w.toFloat() / h,
        key = photoKey(file),
        description = "Photo you sent",
        onClose = onClose,
    )
}

/** A picture on black like a photo viewer, with Close, Save and Share over it. */
@Ui
private fun PictureViewer(
    @Once file: File?,
    @Once ratio: Float,
    @Once key: String,
    @Once description: String,
    @Once onClose: () -> Unit,
    @Once footer: (@Ui () -> Unit)? = null,
) {
    // Light bar icons over black, whatever the app's theme; restored when the viewer closes.
    SystemBars(darkIcons = false)
    val context = appContext()
    val scope = currentCoroutineScope()
    val toasts = ToasterState()
    onCleanup(toasts::close)
    val shown = file?.takeIf { it.exists() }
    Box(Modifier.fillMaxSize().background(VIEWER_BACKGROUND)) {
        if (shown != null) {
            // The image node is exactly the fitted picture, not the whole screen, so the flight
            // morphs between the thumbnail and the picture itself (no letterbox, no zoom jump).
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Image(
                    source = shown,
                    contentDescription = description,
                    modifier = Modifier.aspectRatio(ratio).sharedElement(key),
                    contentScale = ContentScale.Crop,
                    aspectRatio = ratio,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassIconButton(
                symbol = Symbols.Rounded.Close,
                contentDescription = "Close",
                onClick = onClose,
            )
            Spacer(Modifier.weight(1f))
            if (shown != null) {
                if (canSaveImageToGallery) {
                    GlassIconButton(
                        symbol = Symbols.Rounded.Download,
                        contentDescription = "Save to gallery",
                        onClick = {
                            scope.launch {
                                val saved =
                                    context.saveImageToGallery(shown, mimeTypeOf(shown), shown.name, GALLERY_ALBUM)
                                if (saved) toasts.success("Saved to your gallery")
                                else toasts.error("Couldn't save the picture")
                            }
                        },
                    )
                }
                GlassIconButton(
                    symbol = Symbols.Rounded.Share,
                    contentDescription = "Share",
                    onClick = {
                        scope.launch {
                            if (!context.shareFile(shown, mimeTypeOf(shown))) {
                                toasts.error("Couldn't share the picture")
                            }
                        }
                    },
                )
            }
        }
        if (shown != null && footer != null) {
            Column(
                Modifier.fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                footer()
            }
        }
        Toaster(toasts)
    }
}

/** What [file] holds, from its first bytes: a provider's image may be saved under any extension. */
internal fun mimeTypeOf(file: File): String {
    val head = ByteArray(12)
    runCatching { file.inputStream().use { it.read(head) } }
    val text = String(head, Charsets.ISO_8859_1)
    return when {
        text.startsWith("\u0089PNG") -> "image/png"
        text.startsWith("RIFF") && text.endsWith("WEBP") -> "image/webp"
        text.startsWith("GIF8") -> "image/gif"
        else -> "image/jpeg"
    }
}

private const val GALLERY_ALBUM = "Raven"
private const val VIEWER_BACKGROUND: Int = 0xFF000000.toInt()
private const val VIEWER_CAPTION: Int = 0xCCFFFFFF.toInt()
