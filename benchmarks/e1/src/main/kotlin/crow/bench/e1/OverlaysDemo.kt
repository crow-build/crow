package crow.bench.e1

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.FontWeight
import crow.ui.IntrinsicSize
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.WindowInsetsType
import crow.ui.anchor
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.padding
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn
import crow.ui.windowInsetsPadding

private val Title =
    TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.SemiBold, color = 0xFF1B1B1F.toInt())
private val Label = TextStyle(fontSizeSp = 16f, color = 0xFF1B1B1F.toInt())
private val Action =
    TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.Medium, color = 0xFF4F378B.toInt())

/**
 * Overlays on the unstyled bases: a dialog over a dimming scrim, and a menu anchored to a button
 * that follows it while the list scrolls (and closes when the button scrolls away). Unstyled on
 * purpose: this is what design systems start from.
 */
@Ui
fun OverlaysDemo(@Once onBack: () -> Unit) {
    var dialogOpen by signal(false)
    var menuOpen by signal(false)
    var picked by signal("nothing yet")
    val more = AnchorRef()
    Column(
        Modifier.fillMaxSize()
            .background(0xFFFEF7FF.toInt())
            .windowInsetsPadding(WindowInsetsType.SystemBars)
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("← Overlays", style = Title, modifier = Modifier.weight(1f).clickable { onBack() })
            Text(
                "More ⋮",
                style = Action,
                modifier = Modifier.anchor(more).padding(8.dp).clickable { menuOpen = true },
            )
        }
        Text("Picked: $picked", style = Label, modifier = Modifier.padding(horizontal = 16.dp))
        Text(
            "Show dialog",
            style = Action,
            modifier = Modifier.padding(16.dp).clickable { dialogOpen = true },
        )
        VerticalScroll(Modifier.fillMaxWidth().weight(1f)) {
            Column {
                For((1..40).toList()) { i ->
                    Text(
                        "Row $i",
                        style = Label,
                        modifier =
                            Modifier.fillMaxWidth().padding(16.dp).clickable { picked = "row $i" },
                    )
                }
            }
        }
    }
    DialogBase(
        dialogOpen,
        onDismissRequest = { dialogOpen = false },
        properties = OverlayProperties(paneTitle = "Discard draft"),
    ) {
        Column(
            Modifier.widthIn(min = 280.dp)
                .padding(horizontal = 24.dp)
                .background(0xFFECE6F0.toInt(), RoundedCornerShape(28.dp))
                .padding(24.dp)
                .overlayPop()
        ) {
            Text("Discard draft?", style = Title)
            Text(
                "Tapping outside, back or Escape closes this. The screen behind is inert.",
                style = Label,
                modifier = Modifier.padding(top = 16.dp),
            )
            Row(Modifier.fillMaxWidth().padding(top = 24.dp)) {
                Box(Modifier.weight(1f))
                Text(
                    "Cancel",
                    style = Action,
                    modifier = Modifier.padding(12.dp).clickable { dialogOpen = false },
                )
                Text(
                    "Discard",
                    style = Action,
                    modifier =
                        Modifier.padding(12.dp).clickable {
                            picked = "discarded"
                            dialogOpen = false
                        },
                )
            }
        }
    }
    PopupBase(
        menuOpen,
        more,
        onDismissRequest = { menuOpen = false },
        alignment = PopupAlignment.End,
        properties = OverlayProperties(modal = true, paneTitle = "More options"),
    ) {
        Column(
            Modifier.widthIn(min = 160.dp)
                .width(IntrinsicSize.Max)
                .background(0xFFF3EDF7.toInt(), RoundedCornerShape(8.dp))
                .padding(vertical = 8.dp)
                .overlayPop()
        ) {
            MenuItem("Rename") {
                picked = "rename"
                menuOpen = false
            }
            MenuItem("Duplicate") {
                picked = "duplicate"
                menuOpen = false
            }
            MenuItem("Delete") {
                picked = "delete"
                menuOpen = false
            }
        }
    }
}

@Ui
private fun MenuItem(@Once label: String, @Once onClick: () -> Unit) {
    Text(
        label,
        style = Label,
        modifier =
            Modifier.fillMaxWidth()
                .clickable { onClick() }
                .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

/**
 * Fades and scales the surface with the open transition of the overlay it is in (read where it's
 * built).
 */
private fun Modifier.overlayPop(): Modifier {
    val progress = LocalOverlay.current?.progress
    return graphicsLayer {
        val p = (progress?.value ?: 1f).coerceIn(0f, 1f)
        alpha = p
        scaleX = 0.92f + 0.08f * p
        scaleY = 0.92f + 0.08f * p
    }
}
