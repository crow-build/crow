package crow.showcase.share

import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.Lens
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.system.IncomingShare
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Spacer
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.align
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import java.util.Locale

/**
 * Displays an [IncomingShare] delivered via Android's Share sheet (`ACTION_SEND` /
 * `ACTION_SEND_MULTIPLE`) or Direct Share (`SHARE-TARGETS.md` §10 decision 7).
 *
 * Renders untrusted shared text, extracted `http(s)` URLs, Direct Share shortcut metadata, and
 * app-owned cached image streams copied by `CrowShareActivity`, and releases cached files when
 * dismissed via [onDismiss].
 */
@Ui
internal fun SharedWithShowcasePage(
    @Once share: IncomingShare?,
    @Once onDismiss: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        VerticalScroll(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 68.dp, start = 16.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (share == null) {
                    Card(Modifier.fillMaxWidth()) {
                        Text(
                            "No incoming share is active.",
                            style = Lens.typography.body,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                } else {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Badge(share.mimeType, variant = BadgeVariant.Secondary)
                        if (share.isMultiple) {
                            Badge("Multiple", variant = BadgeVariant.Outline)
                        }
                        share.shortcutId?.let { shortcutId ->
                            Badge("Direct: $shortcutId", variant = BadgeVariant.Default)
                        }
                        if (share.truncated) {
                            Badge("Truncated", variant = BadgeVariant.Destructive)
                        }
                        if (share.droppedStreamCount > 0) {
                            Badge(
                                "Dropped ${share.droppedStreamCount}",
                                variant = BadgeVariant.Destructive,
                            )
                        }
                    }

                    share.subject?.let { subject ->
                        Text(
                            subject,
                            style = Lens.typography.title2.copy(fontWeight = FontWeight.Bold),
                            color = Lens.colors.foreground,
                        )
                    }

                    share.url?.let { extractedUrl ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "Extracted URL",
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                )
                                Text(
                                    extractedUrl,
                                    style = Lens.typography.body,
                                    color = Lens.colors.accent,
                                )
                            }
                        }
                    }

                    share.text?.let { bodyText ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "Shared Text",
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                )
                                Text(
                                    bodyText,
                                    style = Lens.typography.body,
                                    color = Lens.colors.foreground,
                                )
                            }
                        }
                    }

                    for (stream in share.streams) {
                        val effectiveMime = stream.sniffedMimeType ?: stream.declaredMimeType
                        val isImage = effectiveMime?.startsWith("image/") == true
                        Card(Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (isImage) {
                                    Image(
                                        source = stream.file,
                                        contentDescription = stream.displayName ?: "Shared image",
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .height(260.dp)
                                                .clip(RoundedCornerShape(16.dp)),
                                        contentScale = ContentScale.Fit,
                                    )
                                }
                                Text(
                                    stream.displayName ?: stream.file.name,
                                    style =
                                        Lens.typography.headline.copy(
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                    color = Lens.colors.foreground,
                                )
                                Text(
                                    formatStreamMeta(
                                        sniffedMime = stream.sniffedMimeType,
                                        declaredMime = stream.declaredMimeType,
                                        sizeBytes = stream.sizeBytes,
                                    ),
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = onDismiss,
                        variant = ButtonVariant.Secondary,
                    ) {
                        Text("Done & Clear")
                    }
                }
            }
        }

        FloatingGlassBackPill(
            title = "Shared with Showcase",
            onBack = onDismiss,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 12.dp, start = 16.dp),
        )
    }
}

private fun formatStreamMeta(
    sniffedMime: String?,
    declaredMime: String?,
    sizeBytes: Long,
): String {
    val mimeLabel = sniffedMime ?: declaredMime ?: "unknown"
    val sizeLabel =
        when {
            sizeBytes >= 1024L * 1024L ->
                String.format(Locale.ROOT, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
            sizeBytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", sizeBytes / 1024.0)
            else -> "$sizeBytes B"
        }
    return "$mimeLabel · $sizeLabel"
}
