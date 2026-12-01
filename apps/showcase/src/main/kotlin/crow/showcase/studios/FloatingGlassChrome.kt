package crow.showcase.studios

import crow.lens.Lens
import crow.lens.LensGlass
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.glass
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.padding

/**
 * Standard rounded shape for multi-element Liquid Glass chrome (`16.dp` continuous corners — never
 * `CircleShape` or `999.dp` circle-ends on multi-element pills; single-element small controls use
 * `CircleShape`).
 */
internal val FloatingPillShape: Shape = RoundedCornerShape(16.dp)

/**
 * Floating rounded Liquid Glass header pill combining the Back action and screen title into a
 * single tactile capsule — zero solid top bar background and no `.clip()` (which would crop the
 * continuous glass rim, drop shadow, and interactive press swell).
 */
@Ui
internal fun FloatingGlassBackPill(
    @Once title: String,
    @Once onBack: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once forceLightForeground: Boolean = false,
) {
    val haptics = hapticFeedback()
    Row(
        modifier
            .height(44.dp)
            .glass(style = { LensGlass.Chrome }, shape = FloatingPillShape)
            .clickable {
                haptics.perform(HapticType.Light)
                onBack()
            }
            .padding(start = 12.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Symbols.Rounded.ArrowBack,
            size = 18.dp,
            tint = if (forceLightForeground) 0xFFFFFFFF.toInt() else Lens.colors.foreground,
            contentDescription = "Back",
        )
        Text(
            title,
            style = Lens.typography.headline.copy(fontWeight = FontWeight.SemiBold),
            color = if (forceLightForeground) 0xFFFFFFFF.toInt() else Lens.colors.foreground,
        )
    }
}
