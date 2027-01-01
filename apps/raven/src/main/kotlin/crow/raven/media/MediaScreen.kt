package crow.raven.media

import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.raven.chrome.FloatingGlassTitlePill
import crow.raven.chrome.TopEdge
import crow.raven.chrome.imageKey
import crow.raven.data.MediaItem
import crow.raven.data.MediaRepository
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.symbols.Symbols
import crow.symbols.rounded.BrokenImage
import crow.symbols.rounded.PhotoLibrary
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ContentScale
import crow.ui.ContinuousCornerShape
import crow.ui.Icon
import crow.ui.Image
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.Text
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.aspectRatio
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.plus
import crow.ui.semantics
import crow.ui.sharedElement
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.windowInsets
import crow.ui.windowSize
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TileShape = ContinuousCornerShape(LensRadius.md)

/** Room between tiles, and between a tile and the next line. */
private val TILE_GAP = 6.dp

/** The images made in one stretch of time, under its [title]. */
internal class MediaSection(val title: String, val items: List<MediaItem>)

/**
 * Splits [items] (newest first) by when they were made: today, the week before it, then by month
 * (with its year once that's not this one).
 */
internal fun mediaSections(
    items: List<MediaItem>,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<MediaSection> {
    fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = day(nowMs)
    val thisYear = DateTimeFormatter.ofPattern("LLLL", locale)
    val otherYear = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
    return items
        .groupBy { item ->
            val made = day(item.createdAtMs)
            when {
                !made.isBefore(today) -> "Today"
                made.isAfter(today.minusDays(7)) -> "Last 7 days"
                made.year == today.year -> thisYear.format(made)
                else -> otherYear.format(made)
            }
        }
        .map { (title, made) -> MediaSection(title, made) }
}

/**
 * The right-hand home page: every image generated in any thread, newest first, as square tiles
 * under when they were made (CHAT-V1.md §1, page 2). Tapping one opens the viewer.
 */
@Ui
internal fun MediaScreen(
    @Once media: MediaRepository?,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    val sections = derived {
        mediaSections(media?.items?.value.orEmpty(), System.currentTimeMillis())
    }
    // About 130 dp a tile, at least three across, also after the window turns or resizes.
    val window = windowSize()
    val columns by { (window.width.value / 130f).toInt().coerceAtLeast(3) }
    val padding =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
            PaddingValues(start = 16.dp, top = 64.dp, end = 16.dp, bottom = 24.dp)
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        if (sections.value.isEmpty()) {
            Empty(
                icon = Symbols.Rounded.PhotoLibrary,
                title = "No images yet",
                description = "Ask a raven to draw something. Every picture it makes is kept here.",
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
                for (section in sections.value) {
                    item(key = section.title) {
                        Text(
                            section.title,
                            style = Lens.typography.headline,
                            color = Lens.colors.foreground,
                            modifier =
                                Modifier.padding(top = 16.dp, bottom = 10.dp).semantics {
                                    heading()
                                },
                        )
                    }
                    items(section.items.chunked(columns), key = { line -> line.first().id }) { line
                        ->
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = TILE_GAP),
                            horizontalArrangement = Arrangement.spacedBy(TILE_GAP),
                        ) {
                            For(line, key = { it.id }) { item ->
                                MediaTile(
                                    item,
                                    onClick = { onOpenImage(item) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            For(List(columns - line.size) { it }) { Box(Modifier.weight(1f)) {} }
                        }
                    }
                }
            }
        }
        TopEdge(Modifier.align(Alignment.TopCenter))
        Box(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            FloatingGlassTitlePill(title = "Media")
        }
    }
}

/**
 * One square, cropped tile; a missing file (cloud restores leave images out) shows a broken-image
 * glyph.
 */
@Ui
private fun MediaTile(
    @Once item: MediaItem,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .aspectRatio(1f)
            .clip(TileShape)
            .background(Lens.colors.secondaryBackground)
            .sharedElement(imageKey(item))
            .clickable(onClick = onClick)
            .contentDescription(item.prompt),
        contentAlignment = Alignment.Center,
    ) {
        if (File(item.path).exists()) {
            Image(
                source = File(item.path),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                symbol = Symbols.Rounded.BrokenImage,
                size = 24.dp,
                tint = Lens.colors.mutedForeground,
                contentDescription = null,
            )
        }
    }
}
