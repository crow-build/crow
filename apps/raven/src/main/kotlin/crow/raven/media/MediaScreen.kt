package crow.raven.media

import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.raven.chrome.FloatingGlassTitlePill
import crow.raven.chrome.StatusBarGlass
import crow.raven.chrome.imageKey
import crow.raven.data.MediaItem
import crow.raven.data.MediaRepository
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.symbols.Symbols
import crow.symbols.rounded.BrokenImage
import crow.symbols.rounded.PhotoLibrary
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ContentScale
import crow.ui.Icon
import crow.ui.Image
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.appContext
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
import crow.ui.sharedElement
import crow.ui.statusBarsPadding
import crow.ui.windowInsets
import java.io.File

private val TileShape = RoundedCornerShape(LensRadius.sm)

/**
 * The right-hand home page: every image generated in any thread, newest first, in a grid of square
 * tiles (CHAT-V1.md §1, page 2). Tapping one opens the viewer.
 */
@Ui
internal fun MediaScreen(
    @Once media: MediaRepository?,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    val context = appContext()
    val items = derived { media?.items?.value.orEmpty() }
    // About 130 dp a tile, at least three across, fixed for the page's life.
    val columns = (context.resources.configuration.screenWidthDp / 130).coerceAtLeast(3)
    val padding =
        windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
            PaddingValues(start = 2.dp, top = 64.dp, end = 2.dp, bottom = 16.dp)
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        if (items.value.isEmpty()) {
            Empty(
                icon = Symbols.Rounded.PhotoLibrary,
                title = "No images yet",
                description =
                    "Ask the assistant for a picture to create one. Every image collects here, newest first.",
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
            )
        } else {
            LazyVerticalGrid(
                items = items.value,
                columns = columns,
                key = { it.id },
                modifier = Modifier.fillMaxSize(),
                horizontalSpacing = 2.dp,
                verticalSpacing = 2.dp,
                contentPadding = padding,
            ) { item ->
                MediaTile(item, onClick = { onOpenImage(item) })
            }
        }
        StatusBarGlass(Modifier.align(Alignment.TopCenter))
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
private fun MediaTile(@Once item: MediaItem, @Once onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth()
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
