package crow.bench.e1

import crow.material3.Checkbox
import crow.material3.HorizontalDivider
import crow.material3.MaterialTheme
import crow.material3.RadioButton
import crow.material3.Surface
import crow.material3.Switch
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RadioGroup
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding

/**
 * Gallery section for Material 3 [Checkbox] and [RadioButton] inside [RadioGroup], with a local
 * light/dark toggle that switches the section's [MaterialTheme] live in place.
 */
@Ui
internal fun SelectionGallery() {
    val scheme = lightColorScheme()
    var dark by signal(false)

    var notifications by signal(true)
    var analytics by signal(false)
    var offlineCache by signal(true)
    var densityChoice by signal(0)

    MaterialTheme(colorScheme = scheme) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 1.dp,
            shadowElevation = 1.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = dark,
                        onCheckedChange = { next ->
                            dark = next
                            scheme.applyFrom(if (next) darkColorScheme() else lightColorScheme())
                        },
                    )
                }

                // Checkboxes: checked, unchecked, and disabled states.
                Text(
                    "Checkboxes",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                )
                CheckboxRow(
                    label = "Push notifications",
                    checked = notifications,
                    onCheckedChange = { notifications = it },
                )
                CheckboxRow(
                    label = "Share usage analytics",
                    checked = analytics,
                    onCheckedChange = { analytics = it },
                )
                CheckboxRow(
                    label = "Offline Pokédex cache",
                    checked = offlineCache,
                    onCheckedChange = { offlineCache = it },
                )
                Row(
                    Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row {
                        Checkbox(checked = true, onCheckedChange = {}, enabled = false)
                        Text(
                            "Disabled on",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                    Row {
                        Checkbox(checked = false, onCheckedChange = {}, enabled = false)
                        Text(
                            "Disabled off",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 12.dp))

                // Radio group: mutually exclusive choices plus disabled states.
                Text(
                    "Radio group (layout density)",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                RadioGroup {
                    RadioRow(
                        label = "Standard (default)",
                        selected = densityChoice == 0,
                        onClick = { densityChoice = 0 },
                    )
                    RadioRow(
                        label = "Compact",
                        selected = densityChoice == 1,
                        onClick = { densityChoice = 1 },
                    )
                    RadioRow(
                        label = "Comfortable",
                        selected = densityChoice == 2,
                        onClick = { densityChoice = 2 },
                    )
                }
                Row(
                    Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row {
                        RadioButton(selected = true, onClick = {}, enabled = false)
                        Text(
                            "Disabled selected",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                    Row {
                        RadioButton(selected = false, onClick = {}, enabled = false)
                        Text(
                            "Disabled off",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun CheckboxRow(
    @Once label: String,
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) }) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Ui
private fun RadioRow(
    @Once label: String,
    selected: Boolean,
    @Once onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clickable { onClick() }) {
        RadioButton(
            selected = selected,
            onClick = onClick,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}
