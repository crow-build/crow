package crow.bench.e1

import crow.material3.AssistChip
import crow.material3.Card
import crow.material3.ElevatedCard
import crow.material3.FilterChip
import crow.material3.InputChip
import crow.material3.MaterialTheme
import crow.material3.OutlinedCard
import crow.material3.Switch
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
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
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding

/**
 * Gallery section for Material 3 cards (`Card`, `ElevatedCard`, `OutlinedCard`) and chips
 * (`AssistChip`, `FilterChip`, `InputChip`), with a local light/dark toggle that switches the
 * section's [MaterialTheme] in place.
 */
@Ui
internal fun CardsChipsGallery() {
    var dark by signal(false)
    val scheme = lightColorScheme()

    var elevatedTaps by signal(0)
    var outlinedTaps by signal(0)
    var assistTaps by signal(0)
    var filterPhotos by signal(true)
    var filterVideos by signal(false)
    var inputKotlin by signal(true)
    var inputAndroid by signal(false)

    MaterialTheme(colorScheme = scheme) {
        Column(
            Modifier.fillMaxWidth()
                .background(scheme.surface, RoundedCornerShape(16.dp))
                .padding(12.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = dark,
                    onCheckedChange = {
                        dark = it
                        scheme.applyFrom(if (it) darkColorScheme() else lightColorScheme())
                    },
                    modifier = Modifier.contentDescription("Dark theme"),
                )
            }

            // Cards
            Column(Modifier.padding(top = 12.dp)) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Filled Card", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Static surfaceContainerHighest container with 12 dp corners.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                ElevatedCard(
                    onClick = { elevatedTaps++ },
                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            "Elevated Card ($elevatedTaps)",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Tap to press: elevation rises 1 dp → 3 dp with state layer.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                OutlinedCard(
                    onClick = { outlinedTaps++ },
                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            "Outlined Card ($outlinedTaps)",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "1 dp outlineVariant border; elevation rises 0 dp → 1 dp on press.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                Card(
                    onClick = {},
                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                    enabled = false,
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Disabled Card", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Non-interactive, 12% container and 38% content opacity.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            // Chips
            Text(
                "Assist Chips",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = { assistTaps++ },
                    label = { Text("Action ($assistTaps)") },
                    leadingIcon = { Text("★") },
                )
                AssistChip(
                    onClick = { assistTaps++ },
                    label = { Text("Plain") },
                )
                AssistChip(
                    onClick = {},
                    label = { Text("Disabled") },
                    enabled = false,
                )
            }

            Text(
                "Filter Chips",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = filterPhotos,
                    onClick = { filterPhotos = !filterPhotos },
                    label = { Text("Photos") },
                    leadingIcon = { Text(if (filterPhotos) "✓" else "○") },
                )
                FilterChip(
                    selected = filterVideos,
                    onClick = { filterVideos = !filterVideos },
                    label = { Text("Videos") },
                )
                FilterChip(
                    selected = true,
                    onClick = {},
                    label = { Text("Locked") },
                    enabled = false,
                )
            }

            Text(
                "Input Chips",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InputChip(
                    selected = inputKotlin,
                    onClick = { inputKotlin = !inputKotlin },
                    label = { Text("Kotlin") },
                    leadingIcon = { Text("●") },
                    trailingIcon = { Text("×") },
                )
                InputChip(
                    selected = inputAndroid,
                    onClick = { inputAndroid = !inputAndroid },
                    label = { Text("Android") },
                    trailingIcon = { Text("×") },
                )
            }
        }
    }
}
