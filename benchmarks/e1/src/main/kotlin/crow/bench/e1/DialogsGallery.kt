package crow.bench.e1

import crow.material3.AlertDialog
import crow.material3.AlertDialogDefaults
import crow.material3.BasicAlertDialog
import crow.material3.Button
import crow.material3.DropdownMenu
import crow.material3.DropdownMenuItem
import crow.material3.FilledTonalButton
import crow.material3.HorizontalDivider
import crow.material3.MaterialTheme
import crow.material3.OutlinedButton
import crow.material3.Surface
import crow.material3.TextButton
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Settings
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.align
import crow.ui.anchor
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.widthIn

@Ui
internal fun DialogsGallery() {
    val scheme = MaterialTheme.colorScheme
    var alertOpen by signal(false)
    var iconAlertOpen by signal(false)
    var basicOpen by signal(false)
    var menuOpen by signal(false)
    val menuAnchor = AnchorRef()
    var status by signal("Tap a button to open a Material 3 dialog or menu")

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
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { alertOpen = true }) { Text("Alert dialog") }
                FilledTonalButton(onClick = { iconAlertOpen = true }) { Text("With icon") }
                OutlinedButton(onClick = { basicOpen = true }) { Text("Basic") }
            }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.anchor(menuAnchor),
                ) {
                    Text("Dropdown menu")
                }
            }
        }
    }

    DropdownMenu(
        expanded = menuOpen,
        onDismissRequest = {
            status = "Dismissed menu"
            menuOpen = false
        },
        anchor = menuAnchor,
    ) {
        DropdownMenuItem(
            text = { Text("Settings") },
            leadingIcon = { Icon(Symbols.Rounded.Settings, size = 20.dp) },
            trailingIcon = { Text("⌘,") },
            onClick = {
                status = "Selected Settings"
                menuOpen = false
            },
        )
        DropdownMenuItem(
            text = { Text("Add to favorites") },
            leadingIcon = { Icon(Symbols.Rounded.Favorite, size = 20.dp) },
            trailingIcon = { Text("⌘F") },
            onClick = {
                status = "Selected Add to favorites"
                menuOpen = false
            },
        )
        DropdownMenuItem(
            text = { Text("Mute alerts") },
            leadingIcon = { Icon(Symbols.Rounded.Notifications, size = 20.dp) },
            enabled = false,
            onClick = {
                status = "Selected Mute alerts"
                menuOpen = false
            },
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("Delete") },
            leadingIcon = { Icon(Symbols.Rounded.Delete, size = 20.dp) },
            trailingIcon = { Text("⌫") },
            onClick = {
                status = "Selected Delete"
                menuOpen = false
            },
        )
    }

    AlertDialog(
        open = alertOpen,
        onDismissRequest = {
            status = "Dismissed alert dialog"
            alertOpen = false
        },
        title = { Text("Discard draft?") },
        text = {
            Text(
                "Your unsaved changes will be lost. Tapping outside, Back or Escape closes this dialog."
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    status = "Confirmed discard"
                    alertOpen = false
                }
            ) {
                Text("Discard")
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    status = "Cancelled discard"
                    alertOpen = false
                }
            ) {
                Text("Cancel")
            }
        },
    )

    AlertDialog(
        open = iconAlertOpen,
        onDismissRequest = {
            status = "Dismissed icon dialog"
            iconAlertOpen = false
        },
        icon = { Icon(Symbols.Rounded.Delete, size = 24.dp) },
        title = { Text("Delete item?") },
        text = {
            Text(
                "With a hero icon, Material 3 centers the icon and title above the supporting text."
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    status = "Deleted item"
                    iconAlertOpen = false
                }
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    status = "Kept item"
                    iconAlertOpen = false
                }
            ) {
                Text("Keep")
            }
        },
    )

    BasicAlertDialog(
        open = basicOpen,
        onDismissRequest = {
            status = "Dismissed basic dialog"
            basicOpen = false
        },
    ) {
        Surface(
            shape = AlertDialogDefaults.shape,
            color = scheme.surfaceContainerHigh,
            shadowElevation = AlertDialogDefaults.ShadowElevation,
        ) {
            Column(Modifier.widthIn(min = 280.dp, max = 560.dp).padding(24.dp)) {
                Text("Custom dialog surface", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Built on BasicAlertDialog with custom layout while keeping M3 motion, scrim, and modal focus.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp, bottom = 20.dp),
                )
                Row(Modifier.align(Alignment.End)) {
                    Button(
                        onClick = {
                            status = "Closed basic dialog"
                            basicOpen = false
                        }
                    ) {
                        Text("Got it")
                    }
                }
            }
        }
    }
}
