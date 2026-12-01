package crow.bench.e1

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.Popover
import crow.lens.ToastAction
import crow.lens.ToasterState
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay

/** Gallery section showcasing Lens's Sonner-style [crow.lens.Toaster] and glass [Popover]. */
@Ui
fun LensToastsSection(@Once toaster: ToasterState, @Once onStatus: (String) -> Unit) {
    var popoverOpen by signal(false)
    var promiseCount by signal(0)
    val popoverAnchor = AnchorRef()

    ListGroup(
        header = "Toasts & Popover",
        footer =
            "Up to three toasts stack and fan out while touched; swipe down or sideways to dismiss. The popover points at its anchor with a glass arrow that slides near edges and flips automatically.",
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        toaster.toast(
                            message = "Event scheduled",
                            description = "Monday at 9:00 AM",
                            action = ToastAction("Undo") { onStatus("Undid event") },
                        )
                        onStatus("Toast")
                    },
                    size = ButtonSize.Sm,
                ) {
                    Text("Toast")
                }
                Button(
                    onClick = {
                        toaster.success("Changes saved", description = "Synced to iCloud")
                        onStatus("Success toast")
                    },
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.Sm,
                ) {
                    Text("Success")
                }
                Button(
                    onClick = {
                        toaster.error("Upload failed", description = "Check your connection")
                        onStatus("Error toast")
                    },
                    variant = ButtonVariant.Destructive,
                    size = ButtonSize.Sm,
                ) {
                    Text("Error")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val n = ++promiseCount
                        toaster.promise(
                            job = {
                                delay(1_200.milliseconds)
                                if (n % 2 == 0) error("Server unavailable")
                                "report-$n.pdf"
                            },
                            loading = "Exporting report…",
                            success = { "Exported $it" },
                            error = { "Export failed: ${it.message}" },
                        )
                        onStatus("Promise toast")
                    },
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                ) {
                    Text("Promise")
                }
                Button(
                    onClick = {
                        toaster.toast("First update", description = "Background sync started")
                        toaster.success("Photos backed up", description = "12 items uploaded")
                        toaster.toast(
                            "New message",
                            description = "Touch stack to fan out",
                            action = ToastAction("Reply") { onStatus("Replied") },
                        )
                        onStatus("Stack ×3")
                    },
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.Sm,
                ) {
                    Text("Stack ×3")
                }
                Button(
                    onClick = { popoverOpen = !popoverOpen },
                    modifier = Modifier.anchor(popoverAnchor),
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                ) {
                    Text("Popover")
                }
            }
        }
    }

    Popover(
        expanded = popoverOpen,
        onDismissRequest = { popoverOpen = false },
        anchor = popoverAnchor,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Glass Popover", style = Lens.typography.headline)
            LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                Text(
                    "Sized to its content up to 320 dp, with an 18 × 9 dp glass arrow that slides to track its anchor and flips when space is tight.",
                    style = Lens.typography.footnote,
                )
            }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        popoverOpen = false
                        toaster.success("Applied from popover")
                        onStatus("Popover applied")
                    },
                    size = ButtonSize.Sm,
                ) {
                    Text("Apply")
                }
                Button(
                    onClick = { popoverOpen = false },
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.Sm,
                ) {
                    Text("Close")
                }
            }
        }
    }
}
