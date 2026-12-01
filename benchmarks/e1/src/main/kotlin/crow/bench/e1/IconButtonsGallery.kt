package crow.bench.e1

import crow.material3.FilledIconButton
import crow.material3.FilledIconToggleButton
import crow.material3.FilledTonalIconButton
import crow.material3.FilledTonalIconToggleButton
import crow.material3.IconButton
import crow.material3.IconToggleButton
import crow.material3.MaterialTheme
import crow.material3.OutlinedIconButton
import crow.material3.OutlinedIconToggleButton
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.MoreHoriz
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Search
import crow.symbols.rounded.Settings
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

@Ui
internal fun IconButtonsGallery() {
    var lastAction by signal("None")
    var standardOn by signal(false)
    var filledOn by signal(true)
    var tonalOn by signal(false)
    var outlinedOn by signal(true)

    Column {
        Text("Standard · Filled · Tonal · Outlined", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = { lastAction = "Standard" }) {
                Icon(Symbols.Rounded.Settings, contentDescription = "Standard icon button")
            }
            FilledIconButton(onClick = { lastAction = "Filled" }) {
                Icon(Symbols.Rounded.Add, contentDescription = "Filled icon button")
            }
            FilledTonalIconButton(onClick = { lastAction = "Tonal" }) {
                Icon(Symbols.Rounded.Search, contentDescription = "Tonal icon button")
            }
            OutlinedIconButton(onClick = { lastAction = "Outlined" }) {
                Icon(Symbols.Rounded.MoreHoriz, contentDescription = "Outlined icon button")
            }
        }

        Text(
            "Toggles (last: $lastAction)",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconToggleButton(checked = standardOn, onCheckedChange = { standardOn = it }) {
                Icon(
                    Symbols.Rounded.Favorite,
                    contentDescription = "Favorite toggle",
                    style = if (standardOn) SymbolStyle.Filled else SymbolStyle.Regular,
                )
            }
            FilledIconToggleButton(checked = filledOn, onCheckedChange = { filledOn = it }) {
                Icon(
                    Symbols.Rounded.Favorite,
                    contentDescription = "Filled favorite toggle",
                    style = if (filledOn) SymbolStyle.Filled else SymbolStyle.Regular,
                )
            }
            FilledTonalIconToggleButton(checked = tonalOn, onCheckedChange = { tonalOn = it }) {
                Icon(
                    Symbols.Rounded.Notifications,
                    contentDescription = "Tonal notifications toggle",
                    style = if (tonalOn) SymbolStyle.Filled else SymbolStyle.Regular,
                )
            }
            OutlinedIconToggleButton(checked = outlinedOn, onCheckedChange = { outlinedOn = it }) {
                Icon(
                    Symbols.Rounded.Favorite,
                    contentDescription = "Outlined favorite toggle",
                    style = if (outlinedOn) SymbolStyle.Filled else SymbolStyle.Regular,
                )
            }
        }

        Text(
            "Disabled",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = { lastAction = "Disabled" }, enabled = false) {
                Icon(Symbols.Rounded.Settings, contentDescription = "Disabled standard")
            }
            FilledIconButton(onClick = { lastAction = "Disabled" }, enabled = false) {
                Icon(Symbols.Rounded.Add, contentDescription = "Disabled filled")
            }
            FilledTonalIconButton(onClick = { lastAction = "Disabled" }, enabled = false) {
                Icon(Symbols.Rounded.Search, contentDescription = "Disabled tonal")
            }
            OutlinedIconButton(onClick = { lastAction = "Disabled" }, enabled = false) {
                Icon(Symbols.Rounded.MoreHoriz, contentDescription = "Disabled outlined")
            }
        }
    }
}
