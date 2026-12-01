package crow.material3

import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.TextStyle
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.size
import crow.ui.widthIn

/** Default measurements, shapes and color tokens for Material 3 [Badge] and [BadgedBox]. */
public object BadgeDefaults {
    /** Diameter of a small dot [Badge] with no content (Material 3 spec: 6 dp). */
    public val SmallBadgeSize: Dp = 6.dp

    /** Height and minimum width of a [Badge] displaying a count or short label (16 dp). */
    public val LargeBadgeSize: Dp = 16.dp

    /** Full pill shape for a large [Badge] (8 dp radius at 16 dp height). */
    public val LargeBadgeShape: Shape = RoundedCornerShape(8.dp)

    /** Default container color (`error`). Read inside a tracked scope to follow theme switches. */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.error

    /** Default content color (`onError`). Read inside a tracked scope to follow theme switches. */
    public val contentColor: Int
        get() = MaterialTheme.colorScheme.onError
}

/** Material 3 `labelSmall` (11 sp Medium) used inside large badges. */
private val BadgeTextStyle = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.Medium)

/**
 * Computes the `(translationX, translationY)` in px that anchors a badge of size ([badgeWidthPx],
 * [badgeHeightPx]) to the top-end corner of an anchor of size ([anchorWidthPx], [anchorHeightPx]).
 *
 * Small dot badges align flush to the anchor's top-end corner; large content badges overlap the
 * top-end corner by 3/8 of their height (6 dp at 16 dp height) and rise 1/4 of their height (4 dp)
 * above the anchor's top edge, matching Material 3 at every display density.
 */
internal fun badgedBoxTranslationX(
    anchorWidthPx: Int,
    anchorHeightPx: Int,
    badgeWidthPx: Int,
    badgeHeightPx: Int,
    density: Float = 1f,
    isRtl: Boolean = false,
): Float {
    if (anchorWidthPx <= 0 || badgeWidthPx <= 0 || badgeHeightPx <= 0) return 0f
    val isSmallDot = isSmallBadgeDot(badgeWidthPx, badgeHeightPx, density)
    val ltr =
        if (isSmallDot) {
            (anchorWidthPx - badgeWidthPx).toFloat()
        } else {
            anchorWidthPx - badgeHeightPx * 0.375f
        }
    return if (isRtl) -ltr else ltr
}

internal fun badgedBoxTranslationY(
    anchorHeightPx: Int,
    badgeWidthPx: Int,
    badgeHeightPx: Int,
    density: Float = 1f,
): Float {
    if (anchorHeightPx <= 0 || badgeWidthPx <= 0 || badgeHeightPx <= 0) return 0f
    val isSmallDot = isSmallBadgeDot(badgeWidthPx, badgeHeightPx, density)
    return if (isSmallDot) 0f else -badgeHeightPx * 0.25f
}

/**
 * Distinguishes a 6 dp small dot badge from a 16 dp+ content badge using density-scaled
 * [BadgeDefaults.SmallBadgeSize] rather than comparing against the anchor's height (so a 16 dp
 * single-digit badge on a 40–48 dp icon button or avatar is never misclassified as a dot).
 */
private fun isSmallBadgeDot(badgeWidthPx: Int, badgeHeightPx: Int, density: Float): Boolean {
    val maxDotPx = (BadgeDefaults.SmallBadgeSize.value * 1.5f * density).toInt().coerceAtLeast(1)
    return badgeWidthPx <= badgeHeightPx + 1 && badgeHeightPx <= maxDotPx
}

/**
 * A Material 3 badge (Compose's `Badge`): displays a 6 dp status dot when [content] is `null`, or a
 * 16 dp-tall pill with [content] (typically a short count such as `"3"` or `"99+"`) styled in
 * `labelSmall` (11 sp Medium) with [LocalContentColor] and [LocalTextStyle] provided.
 *
 * [containerColor] and [contentColor] are live and default to [Unspecified], resolving to `error`
 * and `onError` reactively so in-place `ColorScheme.applyFrom` theme switches recolor the badge in
 * the draw phase. Whether the badge is a dot or pill is chosen structurally at mount time from
 * `content == null`.
 *
 * @param modifier Modifier applied to the badge (`@Once`).
 * @param containerColor Background ARGB color, or [Unspecified] for
 *   `MaterialTheme.colorScheme.error` (live).
 * @param contentColor Foreground ARGB color provided to [content] via [LocalContentColor], or
 *   [Unspecified] for `MaterialTheme.colorScheme.onError` (live).
 * @param content Optional count or short text slot; omit (`null`) for a 6 dp status dot.
 */
@Ui
public fun Badge(
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    content: (@Ui () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    if (content == null) {
        Box(
            modifier
                .size(BadgeDefaults.SmallBadgeSize)
                .background(
                    if (containerColor == Unspecified) scheme.error else containerColor,
                    Shape.Circle,
                )
        )
    } else {
        val resolvedContent: Read<Int> = derived {
            if (contentColor == Unspecified) scheme.onError else contentColor
        }
        Box(
            modifier
                .widthIn(min = BadgeDefaults.LargeBadgeSize)
                .height(BadgeDefaults.LargeBadgeSize)
                .background(
                    if (containerColor == Unspecified) scheme.error else containerColor,
                    BadgeDefaults.LargeBadgeShape,
                )
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            LocalContentColor(resolvedContent) {
                LocalTextStyle(BadgeTextStyle) {
                    content()
                }
            }
        }
    }
}

/**
 * Anchors a [badge] (typically [Badge]) to the top-right corner of [content] (typically an icon in
 * a [NavigationBarItem] or [Tab]), matching Compose's `BadgedBox`.
 *
 * The badge is positioned in the layer phase (`Modifier.graphicsLayer`) relative to [content]'s
 * measured bounds (`Modifier.onSizeChanged`), staying transparent until both anchor and badge are
 * measured so attaching a badge never shifts the anchor off-center.
 *
 * @param badge Badge slot anchored over [content].
 * @param modifier Modifier applied to the outer container (`@Once`).
 * @param content Anchor content (such as an icon).
 */
@Ui
public fun BadgedBox(
    badge: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val dir = layoutDirection()
    var anchorW by signal(0)
    var anchorH by signal(0)
    var badgeW by signal(0)
    var badgeH by signal(0)

    Box(modifier) {
        Box(
            Modifier.onSizeChanged { w, h ->
                anchorW = w
                anchorH = h
            }
        ) {
            content()
        }
        Box(
            Modifier.onSizeChanged { w, h ->
                    badgeW = w
                    badgeH = h
                }
                .graphicsLayer {
                    val ready = anchorW > 0 && badgeW > 0
                    alpha = if (ready) 1f else 0f
                    translationX =
                        badgedBoxTranslationX(
                            anchorW,
                            anchorH,
                            badgeW,
                            badgeH,
                            density,
                            isRtl = dir.value == LayoutDirection.Rtl,
                        )
                    translationY = badgedBoxTranslationY(anchorH, badgeW, badgeH, density)
                }
        ) {
            badge()
        }
    }
}
