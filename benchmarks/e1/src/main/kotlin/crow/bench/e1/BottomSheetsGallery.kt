package crow.bench.e1

import crow.material3.Button
import crow.material3.FilledTonalButton
import crow.material3.HorizontalDivider
import crow.material3.ListItem
import crow.material3.MaterialTheme
import crow.material3.ModalBottomSheet
import crow.material3.OutlinedButton
import crow.material3.Surface
import crow.material3.TextButton
import crow.material3.rememberModalBottomSheetState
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
import crow.ui.VerticalScroll
import crow.ui.border
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight

@Ui
internal fun BottomSheetsGallery() {
    val scheme = MaterialTheme.colorScheme
    val standardSheet = rememberModalBottomSheetState()
    val fullSheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var status by signal("Tap a button to open a modal bottom sheet")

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
                Button(onClick = { standardSheet.show() }) { Text("Modal sheet") }
                FilledTonalButton(onClick = { fullSheet.show() }) { Text("Full sheet") }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            status = "Dismissed modal sheet"
            standardSheet.hide()
        },
        sheetState = standardSheet,
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Share with", style = MaterialTheme.typography.titleLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { standardSheet.expand() }) { Text("Expand") }
                    TextButton(onClick = { standardSheet.hide() }) { Text("Done") }
                }
            }
            HorizontalDivider(Modifier.padding(top = 8.dp))
            VerticalScroll(Modifier.fillMaxWidth().weight(1f)) {
                Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                    for (i in 1..16) {
                        ListItem(
                            headlineContent = { Text("Destination $i") },
                            supportingContent = { Text("Drag up to expand, or scroll once full") },
                            modifier =
                                Modifier.clickable {
                                    status = "Selected Destination $i"
                                    standardSheet.hide()
                                },
                        )
                    }
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            status = "Dismissed full sheet"
            fullSheet.hide()
        },
        sheetState = fullSheet,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Text("Skip partially expanded", style = MaterialTheme.typography.titleLarge)
            Text(
                "Opened directly at full height with skipPartiallyExpanded = true. Drag down or press Back to dismiss.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
            )
            OutlinedButton(onClick = { fullSheet.hide() }) { Text("Close") }
        }
    }
}
