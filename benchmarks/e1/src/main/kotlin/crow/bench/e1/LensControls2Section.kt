package crow.bench.e1

import crow.lens.ActivityIndicator
import crow.lens.Checkbox
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.ProgressBar
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.Slider
import crow.lens.Stepper
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.GraphicEq
import crow.symbols.rounded.Mic
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import kotlin.math.roundToInt

/**
 * Gallery section for Lens's slider, stepper, progress bars, activity indicator, checkbox, and
 * radio group (task `lens-controls`).
 */
@Ui
fun LensControls2Section() {
    var volume by signal(0.6f)
    var stepped by signal(50f)
    var copies by signal(3)
    var autoUpdates by signal(true)
    var betaChannel by signal(false)
    var quality by signal("Balanced")

    ListGroup(
        header = "Sliders & Stepper",
        footer =
            "Drag the slider knob to see it turn into a Liquid Glass lens. Hold − or + to repeat.",
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Slider(
                value = volume,
                onValueChange = { volume = it },
                modifier = Modifier.fillMaxWidth(),
                leading = { Icon(Symbols.Rounded.Mic, size = 18.dp) },
                trailing = { Icon(Symbols.Rounded.GraphicEq, size = 18.dp) },
            )
            Text("Steps: ${stepped.roundToInt()}%", style = Lens.typography.footnote)
            Slider(
                value = stepped,
                onValueChange = { stepped = it },
                valueRange = 0f..100f,
                steps = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ListRow(
            title = "Copies: $copies",
            divider = false,
            trailing = { Stepper(copies, onValueChange = { copies = it }, range = 1..20) },
        )
    }

    ListGroup(header = "Progress & Activity") {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Determinate (${(volume * 100f).roundToInt()}%)", style = Lens.typography.footnote)
            ProgressBar(progress = { volume }, modifier = Modifier.fillMaxWidth())
            Text("Indeterminate", style = Lens.typography.footnote)
            ProgressBar(modifier = Modifier.fillMaxWidth())
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActivityIndicator(size = 20.dp)
                ActivityIndicator(size = 28.dp, color = Lens.colors.accent)
                Text("Syncing…", style = Lens.typography.subheadline)
            }
        }
    }

    ListGroup(header = "Selection") {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Checkbox(
                checked = autoUpdates,
                onCheckedChange = { autoUpdates = it },
                label = "Automatic updates",
            )
            Checkbox(
                checked = betaChannel,
                onCheckedChange = { betaChannel = it },
                label = "Beta releases",
            )
            Checkbox(
                checked = true,
                onCheckedChange = {},
                enabled = false,
                label = "Required telemetry",
            )
            RadioGroup(Modifier.padding(top = 8.dp)) {
                RadioItem(
                    selected = quality == "Low",
                    onClick = { quality = "Low" },
                    label = "Data saver",
                )
                RadioItem(
                    selected = quality == "Balanced",
                    onClick = { quality = "Balanced" },
                    label = "Balanced",
                )
                RadioItem(
                    selected = quality == "High",
                    onClick = { quality = "High" },
                    label = "Lossless",
                )
            }
        }
    }
}
