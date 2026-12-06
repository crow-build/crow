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
import crow.ui.GlassStyle
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.WindowInsetsType
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.windowInsets

internal val GlassPillShape = RoundedCornerShape(LensRadius.md)
internal val ComposerGlassShape = RoundedCornerShape(LensRadius.xl)

/** Floating rounded glass title pill for top chrome (text inside, so Lens token corners, not a capsule). */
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
 * Content scrolls under the status bar on every page; the status bar stays see-through. A strip of
 * Lens's frosted glass sits behind the status icons, so the content shows through blurred and the
 * icons stay legible over any text (bare, the clock collided with whatever scrolled under it).
 * Place it in a `Box` above the content.
 */
@Ui
internal fun StatusBarGlass(@Once modifier: Modifier = Modifier) {
    val statusBar = windowInsets().asPaddingValues(WindowInsetsType.StatusBars)
    Box(
        modifier
            .fillMaxWidth()
            .height { statusBar.top }
            .glass(
                style = { statusBarGlass(Lens.colors.groupedBackground) },
                shape = RectangleShape,
            )
    )
}

/**
 * A bar, not a floating card: blur and a translucent wash of the page color, with no rim,
 * refraction, fresnel or shadow, so it reads as part of the page rather than a box on top.
 */
private fun statusBarGlass(page: Int): GlassStyle =
    GlassStyle(
        blur = 16.dp,
        refractionHeight = 0.dp,
        refractionAmount = 0.dp,
        saturation = 1.1f,
        tint = (page and 0x00FFFFFF) or 0xB3000000.toInt(),
        rim = 0x00000000,
        rimWidth = 0.dp,
        fresnel = 0f,
        shadow = null,
        fallback = (page and 0x00FFFFFF) or 0xF2000000.toInt(),
    )

/** The Lens glass for Chat's [GlassLook] setting (the names match). */
internal fun GlassLook.lens(): LensGlassAppearance = LensGlassAppearance.valueOf(name)

/**
 * The shared-element key of an image: its chat bubble, its Media tile and the viewer share it, so
 * opening one flies it into the viewer and closing flies it back. The chat and Media pages are both
 * mounted in the pager; the transition picks the copy that is on screen.
 */
internal fun imageKey(item: MediaItem): String = "image-${item.id}"

/**
 * The accent to theme with: the picked color, or for [ChatAccent.Wallpaper] a Lens accent from the
 * wallpaper.
 */
internal fun resolveAccent(accent: ChatAccent, wallpaper: Int?): Int =
    if (accent == ChatAccent.Wallpaper && wallpaper != null) LensColors.fromSeed(wallpaper)
    else accent.color
