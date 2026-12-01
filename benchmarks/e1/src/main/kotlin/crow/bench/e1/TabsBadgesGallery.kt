package crow.bench.e1

import crow.material3.Badge
import crow.material3.BadgedBox
import crow.material3.MaterialTheme
import crow.material3.MultiChoiceSegmentedButtonRow
import crow.material3.PrimaryTabRow
import crow.material3.ScrollableTabRow
import crow.material3.SecondaryTabRow
import crow.material3.SegmentedButton
import crow.material3.SegmentedButtonDefaults
import crow.material3.SingleChoiceSegmentedButtonRow
import crow.material3.Switch
import crow.material3.Tab
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size

@Ui
internal fun TabsBadgesGallery() {
    val scheme = lightColorScheme()
    var dark by signal(false)
    var primaryTab by signal(0)
    var secondaryTab by signal(0)
    var scrollableTab by signal(0)
    var singleChoice by signal(0)
    var wifi by signal(true)
    var bt by signal(false)
    var nfc by signal(true)

    MaterialTheme(colorScheme = scheme) {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(scheme.surface)
                .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(all = 12.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Dark theme", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = dark,
                    onCheckedChange = {
                        dark = it
                        scheme.applyFrom(if (it) darkColorScheme() else lightColorScheme())
                    },
                )
            }

            // PrimaryTabRow: icon + text tabs with varying label widths so the 3 dp indicator
            // slides and resizes.
            Text(
                "Primary tabs",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            )
            PrimaryTabRow(selectedTabIndex = primaryTab) {
                Tab(
                    selected = primaryTab == 0,
                    onClick = { primaryTab = 0 },
                    icon = { Text("✈", style = TextStyle(fontSizeSp = 18f)) },
                    text = { Text("Flights") },
                )
                Tab(
                    selected = primaryTab == 1,
                    onClick = { primaryTab = 1 },
                    icon = {
                        BadgedBox(badge = { Badge() }) {
                            Text("★", style = TextStyle(fontSizeSp = 18f))
                        }
                    },
                    text = { Text("Trips") },
                )
                Tab(
                    selected = primaryTab == 2,
                    onClick = { primaryTab = 2 },
                    icon = { Text("⊞", style = TextStyle(fontSizeSp = 18f)) },
                    text = { Text("Collections") },
                )
            }

            // SecondaryTabRow: text-only tabs with full-width 2 dp indicator.
            Text(
                "Secondary tabs",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
            )
            SecondaryTabRow(selectedTabIndex = secondaryTab) {
                Tab(
                    selected = secondaryTab == 0,
                    onClick = { secondaryTab = 0 },
                    text = { Text("Overview") },
                )
                Tab(
                    selected = secondaryTab == 1,
                    onClick = { secondaryTab = 1 },
                    text = { Text("Specs") },
                )
                Tab(
                    selected = secondaryTab == 2,
                    onClick = { secondaryTab = 2 },
                    text = { Text("Reviews") },
                )
            }

            // ScrollableTabRow: varying-width tabs scrolling smoothly with edge padding and layer
            // indicator.
            Text(
                "Scrollable tabs",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
            )
            val scrollTabs =
                listOf(
                    "For you",
                    "Top charts",
                    "Categories",
                    "Editors' Choice",
                    "Family",
                    "Premium",
                )
            ScrollableTabRow(selectedTabIndex = scrollableTab) {
                scrollTabs.forEachIndexed { idx, title ->
                    Tab(
                        selected = scrollableTab == idx,
                        onClick = { scrollableTab = idx },
                        text = { Text(title) },
                    )
                }
            }

            // SingleChoiceSegmentedButtonRow: radio-group semantics, pill end shapes, animated
            // checkmark.
            Text(
                "Single-choice segmented",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
            )
            SingleChoiceSegmentedButtonRow {
                val labels = listOf("Day", "Week", "Month")
                labels.forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = singleChoice == index,
                        onClick = { singleChoice = index },
                        shape = SegmentedButtonDefaults.itemShape(index, labels.size),
                        label = { Text(label) },
                    )
                }
            }

            // MultiChoiceSegmentedButtonRow: checkbox semantics, independent toggling.
            Text(
                "Multi-choice segmented",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
            )
            MultiChoiceSegmentedButtonRow {
                SegmentedButton(
                    checked = wifi,
                    onCheckedChange = { wifi = it },
                    shape = SegmentedButtonDefaults.itemShape(0, 3),
                    label = { Text("Wi-Fi") },
                )
                SegmentedButton(
                    checked = bt,
                    onCheckedChange = { bt = it },
                    shape = SegmentedButtonDefaults.itemShape(1, 3),
                    label = { Text("BT") },
                )
                SegmentedButton(
                    checked = nfc,
                    onCheckedChange = { nfc = it },
                    shape = SegmentedButtonDefaults.itemShape(2, 3),
                    label = { Text("NFC") },
                )
            }

            // Badges & BadgedBox: dot, single-digit count, overflow count, and standalone pills.
            Text(
                "Badges",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
            )
            Row(
                Modifier.padding(top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                BadgedBox(badge = { Badge() }) {
                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                        Text("✉", style = TextStyle(fontSizeSp = 22f))
                    }
                }
                BadgedBox(badge = { Badge { Text("3") } }) {
                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                        Text("🔔", style = TextStyle(fontSizeSp = 20f))
                    }
                }
                BadgedBox(badge = { Badge { Text("99+") } }) {
                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                        Text("★", style = TextStyle(fontSizeSp = 22f))
                    }
                }
                Badge { Text("NEW") }
                Badge()
            }

            Text(
                "Primary: ${listOf("Flights", "Trips", "Collections")[primaryTab]} · " +
                    "Secondary: ${listOf("Overview", "Specs", "Reviews")[secondaryTab]} · " +
                    "Range: ${listOf("Day", "Week", "Month")[singleChoice]}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
