package crow.raven.chrome

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensColors
import crow.lens.LensGlassAppearance
import crow.lens.LensRadius
import crow.raven.data.ChatAccent
import crow.raven.data.GlassLook
import crow.raven.data.MediaItem
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollEdge
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.WindowInsetsType
import crow.ui.animateText
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.scrollEdgeEffect
import crow.ui.windowInsets
import java.io.File

internal val GlassPillShape = ContinuousCornerShape(LensRadius.md)
internal val ComposerGlassShape = ContinuousCornerShape(LensRadius.xl)

/**
 * Floating rounded glass title pill for top chrome (text inside, so Lens token corners, not a
 * capsule).
 */
@Ui
internal fun FloatingGlassTitlePill(
    title: String,
    @Once modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .height(44.dp)
            .glass(
                style = { Lens.glass.chrome },
                shape = GlassPillShape,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = Lens.typography.headline,
            color = Lens.colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A screen's leading action and its title in one floating glass pill: back + title on a pushed
 * screen, threads + title in a chat. One pill, because the action belongs to the title. Tapping
 * anywhere on it runs [onClick].
 */
@Ui
internal fun GlassActionPill(
    @Once symbol: Symbol,
    @Once contentDescription: String,
    title: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .height(44.dp)
            .minimumTouchTarget()
            .glass(
                style = { Lens.glass.chrome },
                shape = GlassPillShape,
            )
            .clickable { onClick() }
            // Announced as its action ("Back", "Threads"), like a back button; the title is what it
            // shows.
            .contentDescription(contentDescription)
            .padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            symbol = symbol,
            size = 20.dp,
            tint = Lens.colors.foreground,
            contentDescription = null,
        )
        Text(
            text = title,
            style = Lens.typography.headline,
            color = Lens.colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.animateText(),
        )
    }
}

/**
 * A round glass icon button for the floating top chrome: Lens's glass [Button] with a 20 dp glyph.
 */
@Ui
internal fun GlassIconButton(
    @Once symbol: Symbol,
    @Once contentDescription: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier.contentDescription(contentDescription),
        variant = ButtonVariant.Glass,
        size = ButtonSize.Icon,
    ) {
        Icon(symbol = symbol, size = 20.dp, contentDescription = null)
    }
}

/**
 * Content scrolls under the status bar and the floating buttons on every page: near the top it
 * blurs and dissolves into [page], the page's own color, so the clock and the titles stay legible
 * and no edge shows. Place it in a `Box` above the content and below the buttons.
 */
@Ui
internal fun TopEdge(
    @Once modifier: Modifier = Modifier,
    @Once page: (LensColors) -> Int = LensColors::groupedBackground,
) {
    val statusBar = windowInsets().asPaddingValues(WindowInsetsType.StatusBars)
    // Read when it draws, outside this tree's theme: captured now, its colors stay live.
    val colors = Lens.colors
    Box(
        modifier
            .fillMaxWidth()
            .height { statusBar.top + TOP_EDGE_HEIGHT }
            .scrollEdgeEffect(ScrollEdge.Top) { page(colors) }
    )
}

/** [TopEdge] for what floats at the bottom, [height] of it above the navigation bar or keyboard. */
@Ui
internal fun BottomEdge(
    @Once modifier: Modifier = Modifier,
    @Once page: (LensColors) -> Int = LensColors::groupedBackground,
    @Once height: () -> Dp,
) {
    val insets = windowInsets().asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime)
    val colors = Lens.colors
    Box(
        modifier
            .fillMaxWidth()
            .height { insets.bottom + height() }
            .scrollEdgeEffect(ScrollEdge.Bottom) { page(colors) }
    )
}

/** The floating title row, 10 dp above and below 44 dp buttons, and a little to fade out in. */
private val TOP_EDGE_HEIGHT = 72.dp

/** The Lens glass for Chat's [GlassLook] setting (the names match). */
internal fun GlassLook.lens(): LensGlassAppearance = LensGlassAppearance.valueOf(name)

/**
 * The shared-element key of an image: its chat bubble, its Media tile and the viewer share it, so
 * opening one flies it into the viewer and closing flies it back. The chat and Media pages are both
 * mounted in the pager; the transition picks the copy that is on screen.
 */
internal fun imageKey(item: MediaItem): String = "image-${item.id}"

/** [imageKey] for a photo the person sent: its file name is unique. */
internal fun photoKey(file: File): String = "photo-${file.name}"

/**
 * The accent to theme with: the picked color, the open [raven]'s own for [ChatAccent.Raven], or for
 * [ChatAccent.Wallpaper] a Lens accent from the wallpaper.
 */
internal fun resolveAccent(accent: ChatAccent, wallpaper: Int?, raven: Int? = null): Int =
    when {
        accent == ChatAccent.Raven && raven != null -> raven
        accent == ChatAccent.Wallpaper && wallpaper != null -> LensColors.fromSeed(wallpaper)
        else -> accent.color
    }
