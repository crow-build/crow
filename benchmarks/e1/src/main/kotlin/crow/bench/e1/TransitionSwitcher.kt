package crow.bench.e1

import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.ScreenChange
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Cube3DTransition
import crow.ui.CupertinoSlideTransition
import crow.ui.DepthZoomTransition
import crow.ui.FadeThroughTransition
import crow.ui.FadeTransition
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.MaterialPredictiveTransition
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.ScaleTransition
import crow.ui.SharedAxis
import crow.ui.SharedAxisTransition
import crow.ui.SlideNavTransition
import crow.ui.SlideOverTransition
import crow.ui.StackedCardsTransition
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding

internal data class TransitionPreset(
    val label: String,
    val create: () -> NavTransition,
)

internal val TransitionPresets: List<TransitionPreset> =
    listOf(
        TransitionPreset("Slide") { SlideNavTransition() },
        TransitionPreset("Axis X") { SharedAxisTransition(SharedAxis.X) },
        TransitionPreset("Axis Y") { SharedAxisTransition(SharedAxis.Y) },
        TransitionPreset("Axis Z") { SharedAxisTransition(SharedAxis.Z) },
        TransitionPreset("FadeThrough") { FadeThroughTransition() },
        TransitionPreset("Fade") { FadeTransition() },
        TransitionPreset("SlideOver") { SlideOverTransition() },
        TransitionPreset("Scale") { ScaleTransition() },
        TransitionPreset("Cupertino") { CupertinoSlideTransition() },
        TransitionPreset("Cards 3D") { StackedCardsTransition() },
        TransitionPreset("M3 Back") { MaterialPredictiveTransition() },
        TransitionPreset("Cube 3D") { Cube3DTransition() },
        TransitionPreset("DepthZoom") { DepthZoomTransition() },
    )

/**
 * Delegates [NavHost] transitions to whichever preset the demo's home screen has selected, keeping
 * [NavHost] mounted with one `@Once` transition instance.
 */
internal class SwitchableNavTransition(initial: NavTransition) : NavTransition {
    private var current: NavTransition = initial

    fun select(index: Int) {
        current = TransitionPresets[index].create()
    }

    override val visibleDepth: Int
        get() = current.visibleDepth

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) =
        current.animate(region, change, modal, done)

    override fun seek(
        region: UiRegion,
        change: ScreenChange,
        modal: Boolean,
        event: crow.runtime.BackEvent,
    ) = current.seek(region, change, modal, event)

    override fun animateDepth(
        region: UiRegion,
        targetDepth: Float,
        initialDepth: Float,
        modal: Boolean,
        done: () -> Unit,
    ) = current.animateDepth(region, targetDepth, initialDepth, modal, done)

    override fun seekDepth(
        region: UiRegion,
        baseDepth: Float,
        modal: Boolean,
        event: crow.runtime.BackEvent,
    ) = current.seekDepth(region, baseDepth, modal, event)

    override fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) =
        current.bindDepth(region, onDepth)

    override fun reset(region: UiRegion) = current.reset(region)
}

private val ChipLabel = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Medium)

/**
 * Horizontal strip of chips on the demo's home screen to switch between route transition patterns.
 */
@Ui
internal fun TransitionSwitcher(@Once switcher: SwitchableNavTransition) {
    var selected by signal(0)
    HorizontalScroll(Modifier.padding(vertical = 4.dp)) {
        for (i in TransitionPresets.indices) {
            val preset = TransitionPresets[i]
            Box(
                Modifier.padding(end = 6.dp)
                    .background(
                        if (selected == i) 0xFF6750A4.toInt() else 0xFFE8DEF8.toInt(),
                        RoundedCornerShape(16.dp),
                    )
                    .clickable {
                        selected = i
                        switcher.select(i)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    preset.label,
                    style = ChipLabel,
                    color = if (selected == i) 0xFFFFFFFF.toInt() else 0xFF1D192B.toInt(),
                )
            }
        }
    }
}
