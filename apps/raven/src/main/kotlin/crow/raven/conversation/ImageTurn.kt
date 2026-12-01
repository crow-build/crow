package crow.raven.conversation

import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.Skeleton
import crow.raven.chrome.imageKey
import crow.raven.data.MediaItem
import crow.raven.data.MessageStatus
import crow.raven.data.aspectRatio
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.onCleanup
import crow.signals.signal
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.BrokenImage
import crow.symbols.rounded.Image
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.UiThread
import crow.ui.aspectRatio
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.sharedElement
import crow.ui.shimmer
import crow.ui.widthIn
import java.io.File

/** Generated images keep their real shape, up to this width, with rounded corners. */
private val ImageMaxWidth = 320.dp
internal val GeneratedImageShape = RoundedCornerShape(LensRadius.lg)

/**
 * An image turn's reply (CHAT-V1.md §5): "Generating image" while fal works, then "Generated image"
 * with the image at its real aspect ratio. Tapping the image opens the viewer.
 */
@Ui
internal fun ImageReply(
    @Once message: LiveMessage,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    if (message.status.value == MessageStatus.Streaming) {
        GeneratingImage(message)
    } else if (message.image.value != null) {
        // A reply's image is set once (a new image is a new reply), so read it at mount.
        val image = untrack { message.image.value }
        if (image != null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TraceLabel("Generated image", detail = null, shimmering = false)
                GeneratedImage(image, onClick = { onOpenImage(image) })
            }
        }
    }
}

/** The trace row and a placeholder while the image is queued or generating. */
@Ui
private fun GeneratingImage(@Once message: LiveMessage) {
    // Seconds since the request, ticking while this row is up; the row leaves when the turn ends.
    fun elapsed(): Int =
        ((System.currentTimeMillis() - message.createdAtMs) / 1000L).toInt().coerceAtLeast(0)
    val seconds = signal(elapsed())
    var cancel: (() -> Unit)? = null
    fun tick() {
        cancel =
            UiThread.postDelayed(1_000L) {
                seconds.value = elapsed()
                tick()
            }
    }
    tick()
    onCleanup { cancel?.invoke() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TraceLabel(
            "Generating image",
            detail = progressDetail(message.imageQueuePosition.value, seconds.value),
            shimmering = true,
        )
        Skeleton(
            modifier = Modifier.widthIn(max = ImageMaxWidth).fillMaxWidth().aspectRatio(1f),
            shape = GeneratedImageShape,
        )
    }
}

/** "3 ahead" or "next in line" while queued; seconds elapsed once it's generating. */
internal fun progressDetail(queuePosition: Int?, seconds: Int): String =
    when (queuePosition) {
        null -> "${seconds}s"
        0 -> "next in line"
        else -> "$queuePosition ahead"
    }

/** An image glyph, a label, and a muted detail ("3 ahead", "12s"), the way the trace rows read. */
@Ui
private fun TraceLabel(@Once label: String, detail: String?, @Once shimmering: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            symbol = Symbols.Rounded.Image,
            size = 16.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
        Text(
            text = label,
            style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = Lens.colors.mutedForeground,
            modifier = Modifier.shimmer(enabled = shimmering),
        )
        if (detail != null) {
            Text(
                text = detail,
                style = Lens.typography.subheadline,
                color = Lens.colors.tertiaryLabel,
            )
        }
    }
}

/**
 * [item] at its real shape. The file can be missing: chats come back from a cloud restore, but
 * images stay out of cloud backup (crow.jsonc), so say so instead of drawing an empty frame.
 */
@Ui
internal fun GeneratedImage(
    @Once item: MediaItem,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    val file = File(item.path)
    if (file.exists()) {
        val ratio = item.aspectRatio()
        Image(
            source = file,
            contentDescription = item.prompt,
            modifier =
                modifier
                    .widthIn(max = ImageMaxWidth)
                    .fillMaxWidth()
                    .aspectRatio(ratio)
                    .clip(GeneratedImageShape)
                    .sharedElement(imageKey(item))
                    .clickable(onClick = onClick),
            contentScale = ContentScale.Crop,
            aspectRatio = ratio,
        )
    } else {
        Row(
            modifier
                .background(Lens.colors.secondaryBackground, GeneratedImageShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                symbol = Symbols.Rounded.BrokenImage,
                size = 18.dp,
                tint = Lens.colors.mutedForeground,
                contentDescription = null,
            )
            Text(
                "This image isn't on this device",
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
            )
        }
    }
}
