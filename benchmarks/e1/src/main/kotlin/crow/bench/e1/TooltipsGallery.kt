package crow.bench.e1

import crow.material3.Button
import crow.material3.FilledTonalButton
import crow.material3.MaterialTheme
import crow.material3.PlainTooltip
import crow.material3.RichTooltip
import crow.material3.Surface
import crow.material3.TextButton
import crow.material3.richTooltipState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.border
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.tooltipState
import crow.ui.tooltipTrigger

@Ui
internal fun TooltipsGallery() {
    val scheme = MaterialTheme.colorScheme
    val plainAnchor = AnchorRef()
    val richAnchor = AnchorRef()
    val plainState = tooltipState()
    val richState = richTooltipState()
    var status by signal("Long-press an icon, Tab to it, or tap a preview button")

    Surface(
        modifier =
            Modifier.fillMaxWidth().border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(
                status,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ButtonBase(
                    onClick = { status = "Tapped favorite icon" },
                    modifier =
                        Modifier.size(48.dp)
                            .contentDescription("Favorite")
                            .anchor(plainAnchor)
                            .tooltipTrigger(plainState),
                ) {
                    Box(
                        Modifier.size(40.dp)
                            .background(scheme.secondaryContainer, RoundedCornerShape(20.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "★",
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onSecondaryContainer,
                        )
                    }
                }
                ButtonBase(
                    onClick = { status = "Tapped permissions info" },
                    modifier =
                        Modifier.size(48.dp)
                            .contentDescription("Permissions info")
                            .anchor(richAnchor)
                            .tooltipTrigger(richState),
                ) {
                    Box(
                        Modifier.size(40.dp)
                            .background(scheme.tertiaryContainer, RoundedCornerShape(20.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "i",
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onTertiaryContainer,
                        )
                    }
                }
            }
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        richState.dismiss()
                        plainState.show(persistent = true)
                        status = "Showing plain tooltip"
                    }
                ) {
                    Text("Plain tooltip")
                }
                FilledTonalButton(
                    onClick = {
                        plainState.dismiss()
                        richState.show(persistent = true)
                        status = "Showing rich tooltip"
                    }
                ) {
                    Text("Rich tooltip")
                }
            }
        }
    }

    PlainTooltip(state = plainState, anchor = plainAnchor) {
        Text("Add to favorites")
    }

    RichTooltip(
        state = richState,
        anchor = richAnchor,
        title = { Text("Permissions") },
        action = {
            TextButton(
                onClick = {
                    status = "Opened permissions help"
                    richState.dismiss()
                }
            ) {
                Text("Learn more")
            }
            TextButton(
                onClick = {
                    status = "Dismissed rich tooltip"
                    richState.dismiss()
                }
            ) {
                Text("Dismiss")
            }
        },
    ) {
        Text("Choose who can view, comment on, or edit this document.")
    }
}
