package crow.bench.e1

import crow.material3.MaterialTheme
import crow.material3.Slider
import crow.material3.Surface
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import kotlin.math.roundToInt

/**
 * Gallery section for Material 3's 2024 [Slider]: continuous with a drag value label, discrete with
 * stop indicators, and disabled. Follows the gallery's live light/dark and dynamic theme.
 */
@Ui
internal fun SlidersGallery() {
    var volume by signal(65f)
    var brightness by signal(50f)
    var commits by signal(0)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Continuous", style = MaterialTheme.typography.titleSmall)
                Text(
                    "${volume.roundToInt()}% (commits: $commits)",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Slider(
                value = volume,
                onValueChange = { volume = it },
                valueRange = 0f..100f,
                onValueChangeFinished = { commits++ },
                valueLabel = { "${it.roundToInt()}%" },
                modifier = Modifier.fillMaxWidth().contentDescription("Volume slider"),
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Discrete (4 steps)", style = MaterialTheme.typography.titleSmall)
                Text("${brightness.roundToInt()}%", style = MaterialTheme.typography.labelLarge)
            }
            Slider(
                value = brightness,
                onValueChange = { brightness = it },
                valueRange = 0f..100f,
                steps = 3,
                valueLabel = { "${it.roundToInt()}%" },
                modifier = Modifier.fillMaxWidth().contentDescription("Brightness slider"),
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Disabled", style = MaterialTheme.typography.titleSmall)
                Text("40%", style = MaterialTheme.typography.labelLarge)
            }
            Slider(
                value = 40f,
                onValueChange = {},
                enabled = false,
                valueRange = 0f..100f,
                steps = 3,
                modifier = Modifier.fillMaxWidth().contentDescription("Disabled slider"),
            )
        }
    }
}
