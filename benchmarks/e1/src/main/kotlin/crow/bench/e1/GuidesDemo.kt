package crow.bench.e1

import crow.lens.Balloon
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensTheme
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.FocusPolicy
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SpotlightScrim
import crow.ui.SpotlightShape
import crow.ui.SpotlightTarget
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.anchor
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import crow.ui.weight
import kotlin.time.Duration.Companion.seconds

/**
 * Balloons and spotlights (docs/proposal/GUIDES.md): a glass balloon whose arrow refracts with it,
 * a solid one, one near the edge whose arrow slides to keep pointing at its button, and a tour
 * whose spotlight morphs from one target to the next.
 */
@Ui
fun GuidesDemo(@Once onBack: () -> Unit) {
    val filter = AnchorRef()
    val share = AnchorRef()
    val more = AnchorRef()
    val glassTip = BalloonState()
    val solidTip = BalloonState()
    val edgeTip = BalloonState()
    var step by signal(-1)
    val steps =
        listOf(
            SpotlightTarget(filter, SpotlightShape.Capsule),
            SpotlightTarget(share, SpotlightShape.RoundedRect),
            SpotlightTarget(more, SpotlightShape.Circle),
        )
    val captions =
        listOf(
            "Filter narrows the list.",
            "Share sends it to a friend.",
            "More holds everything else.",
        )
    LensTheme {
        Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
            VerticalScroll(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp)) {
                    Text("Balloons and spotlights", style = Lens.typography.largeTitle)
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                        Button(onClick = { step = 0 }) { Text("Start the tour") }
                        Box(Modifier.weight(1f))
                        Button(onClick = onBack, variant = ButtonVariant.Ghost) { Text("Back") }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 60.dp)) {
                        Box(Modifier.anchor(filter)) {
                            Button(onClick = { glassTip.show() }, variant = ButtonVariant.Glass) {
                                Text("Filter")
                            }
                        }
                        Box(Modifier.weight(1f))
                        Box(Modifier.anchor(share)) {
                            Button(
                                onClick = { solidTip.show() },
                                variant = ButtonVariant.Secondary,
                            ) {
                                Text("Share")
                            }
                        }
                        Box(Modifier.weight(1f))
                        Box(Modifier.anchor(more)) {
                            Button(onClick = { edgeTip.show() }, variant = ButtonVariant.Glass) {
                                Text("•••")
                            }
                        }
                    }
                    // Something colorful for the glass to refract.
                    For((0 until 8).toList()) { i ->
                        val pair =
                            listOf(
                                0xFFFF5F6D.toInt() to 0xFFFFC371.toInt(),
                                0xFF7F00FF.toInt() to 0xFFE100FF.toInt(),
                                0xFF00C9FF.toInt() to 0xFF92FE9D.toInt(),
                                0xFFFC466B.toInt() to 0xFF3F5EFB.toInt(),
                            )[i % 4]
                        Box(
                            Modifier.fillMaxWidth()
                                .height(110.dp)
                                .padding(top = 14.dp)
                                .background(
                                    LinearGradient(listOf(pair.first, pair.second)),
                                    RoundedCornerShape(22.dp),
                                )
                        )
                    }
                    Box(Modifier.navigationBarsPadding())
                }
            }
            Balloon(glassTip, filter, side = PopupSide.Below) {
                Text("Filter by type, year or artist.")
            }
            Balloon(solidTip, share, side = PopupSide.Below, glass = false, duration = 4.seconds) {
                Text("Share a link to this list.")
            }
            Balloon(edgeTip, more, side = PopupSide.Below) {
                Text("The arrow keeps pointing here.")
            }
            Overlay(
                open = step >= 0,
                onDismissRequest = { step = -1 },
                properties = OverlayProperties(focusPolicy = FocusPolicy.Trap, paneTitle = "Tour"),
                placement = OverlayPlacement.Window,
                scrim = { SpotlightScrim(if (step in steps.indices) steps[step] else null) },
            ) {
                Column(Modifier.fillMaxSize().navigationBarsPadding().padding(24.dp)) {
                    Box(Modifier.weight(1f))
                    Text(
                        if (step in captions.indices) captions[step] else "",
                        style = Lens.typography.title3,
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                        Button(onClick = { step = -1 }, variant = ButtonVariant.Ghost) {
                            Text("Skip")
                        }
                        Box(Modifier.weight(1f))
                        Button(onClick = { step = if (step + 1 < steps.size) step + 1 else -1 }) {
                            Text(if (step + 1 < steps.size) "Next" else "Done")
                        }
                    }
                }
            }
        }
    }
}
