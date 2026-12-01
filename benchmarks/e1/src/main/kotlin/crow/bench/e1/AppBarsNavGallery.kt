package crow.bench.e1

import crow.material3.CenterAlignedTopAppBar
import crow.material3.ExtendedFloatingActionButton
import crow.material3.FloatingActionButton
import crow.material3.LargeFloatingActionButton
import crow.material3.MaterialTheme
import crow.material3.NavigationBar
import crow.material3.NavigationBarItem
import crow.material3.SmallFloatingActionButton
import crow.material3.TopAppBar
import crow.material3.TopAppBarDefaults
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.border
import crow.ui.clearAndSetSemantics
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size

@Ui
internal fun AppBarsNavGallery() {
    var selectedTab by signal(0)
    var fabClicks by signal(0)
    var fabExpanded by signal(true)
    var lastAction by signal("None")

    val previewFrame =
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
    val barStyle =
        TopAppBarDefaults.Container +
            style {
                background { MaterialTheme.colorScheme.surfaceContainerLow }
            }

    Column {
        // Static TopAppBar (statusBarInsets = false inside the scrolled gallery preview).
        Box(previewFrame) {
            TopAppBar(
                title = { Text("Messages") },
                navigationIcon = {
                    Box(
                        Modifier.size(40.dp)
                            .clickable { lastAction = "Nav" }
                            .clearAndSetSemantics { contentDescription = "Navigate up" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("←", style = TextStyle(fontSizeSp = 20f))
                    }
                },
                actions = {
                    Box(
                        Modifier.size(40.dp)
                            .clickable { lastAction = "Search" }
                            .clearAndSetSemantics { contentDescription = "Search" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⌕", style = TextStyle(fontSizeSp = 20f))
                    }
                    Box(
                        Modifier.size(40.dp)
                            .clickable { lastAction = "More" }
                            .clearAndSetSemantics { contentDescription = "More options" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⋮", style = TextStyle(fontSizeSp = 20f))
                    }
                },
                style = barStyle,
                statusBarInsets = false,
            )
        }

        // CenterAlignedTopAppBar with asymmetric actions to verify true centering.
        Box(Modifier.padding(top = 8.dp).then(previewFrame)) {
            CenterAlignedTopAppBar(
                title = { Text("Explore") },
                navigationIcon = {
                    Box(
                        Modifier.size(40.dp)
                            .clickable { lastAction = "Menu" }
                            .clearAndSetSemantics { contentDescription = "Menu" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("☰", style = TextStyle(fontSizeSp = 18f))
                    }
                },
                actions = {
                    Box(
                        Modifier.size(40.dp)
                            .clickable { lastAction = "Star" }
                            .clearAndSetSemantics { contentDescription = "Favorite" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("★", style = TextStyle(fontSizeSp = 18f))
                    }
                },
                style = barStyle,
                statusBarInsets = false,
            )
        }

        // NavigationBar with 3 destinations and animated indicator pill.
        Box(Modifier.padding(top = 12.dp).then(previewFrame)) {
            NavigationBar(navigationBarInsets = false) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = {
                        Text(
                            "⌂",
                            style = TextStyle(fontSizeSp = 20f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                    label = { Text("Home") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = {
                        Text(
                            "⌕",
                            style = TextStyle(fontSizeSp = 20f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                    label = { Text("Search") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = {
                        Text(
                            "★",
                            style = TextStyle(fontSizeSp = 20f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                    label = { Text("Saved") },
                )
            }
        }

        Text(
            "Tab: ${when (selectedTab) { 0 -> "Home"
 1 -> "Search"
 else -> "Saved" }} · Action: $lastAction · FAB taps: $fabClicks",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
        )

        // Small, Standard, and Large FABs.
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SmallFloatingActionButton(
                onClick = { fabClicks++ },
                modifier = Modifier.clearAndSetSemantics { contentDescription = "Small add" },
            ) {
                Text("+", style = TextStyle(fontSizeSp = 18f))
            }
            FloatingActionButton(
                onClick = { fabClicks++ },
                modifier = Modifier.clearAndSetSemantics { contentDescription = "Add" },
            ) {
                Text("+", style = TextStyle(fontSizeSp = 24f))
            }
            LargeFloatingActionButton(
                onClick = { fabClicks++ },
                modifier = Modifier.clearAndSetSemantics { contentDescription = "Large add" },
            ) {
                Text("+", style = TextStyle(fontSizeSp = 32f))
            }
        }

        // Extended FAB (tapping toggles expanded/collapsed and increments count).
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ExtendedFloatingActionButton(
                text = { Text("Compose") },
                icon = {
                    Text(
                        "✎",
                        style = TextStyle(fontSizeSp = 18f),
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                },
                onClick = {
                    fabClicks++
                    fabExpanded = !fabExpanded
                },
                expanded = fabExpanded,
            )
            ExtendedFloatingActionButton(onClick = { fabClicks++ }) {
                Text("New note")
            }
        }
    }
}
