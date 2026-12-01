package crow.bench.e1

import crow.material3.Badge
import crow.material3.Button
import crow.material3.DrawerValue
import crow.material3.FilterChip
import crow.material3.HorizontalDivider
import crow.material3.MaterialTheme
import crow.material3.ModalDrawerSheet
import crow.material3.ModalNavigationDrawer
import crow.material3.NavigationDrawerItem
import crow.material3.NavigationDrawerItemDefaults
import crow.material3.NavigationRail
import crow.material3.NavigationRailItem
import crow.material3.NavigationSuiteScaffold
import crow.material3.NavigationSuiteScaffoldDefaults
import crow.material3.NavigationSuiteType
import crow.material3.OutlinedButton
import crow.material3.SmallFloatingActionButton
import crow.material3.Surface
import crow.material3.rememberDrawerState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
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
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

private enum class SuitePreviewMode {
    Auto,
    Compact,
    Medium,
    Expanded,
}

@Ui
internal fun NavigationSuiteGallery() {
    val scheme = MaterialTheme.colorScheme
    val density = displayDensity()
    var railSelected by signal(0)
    var drawerSelected by signal(0)
    var suiteSelected by signal(0)
    var previewMode by signal(SuitePreviewMode.Auto)
    var measuredWidthDp by signal(400f)
    var drawerStatus by signal("Drawer closed")
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val previewFrame =
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))

    fun resolvedLayoutType(): NavigationSuiteType =
        when (previewMode) {
            SuitePreviewMode.Auto ->
                NavigationSuiteScaffoldDefaults.calculateLayoutType(measuredWidthDp.dp)
            SuitePreviewMode.Compact -> NavigationSuiteType.NavigationBar
            SuitePreviewMode.Medium -> NavigationSuiteType.NavigationRail
            SuitePreviewMode.Expanded -> NavigationSuiteType.NavigationDrawer
        }

    fun layoutLabel(type: NavigationSuiteType): String =
        when (type) {
            NavigationSuiteType.NavigationBar -> "NavigationBar (<600 dp)"
            NavigationSuiteType.NavigationRail -> "NavigationRail (600–839 dp)"
            NavigationSuiteType.NavigationDrawer -> "NavigationDrawer (≥840 dp)"
            NavigationSuiteType.None -> "None"
        }

    Column(
        Modifier.fillMaxWidth().onSizeChanged { w, _ ->
            if (w > 0) measuredWidthDp = w / density
        },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. NavigationRail embedded preview (80 dp wide with FAB header and 3 items).
        Box(previewFrame.height(260.dp)) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail(
                    containerColor = scheme.surfaceContainerLow,
                    header = {
                        SmallFloatingActionButton(
                            onClick = { railSelected = (railSelected + 1) % 3 },
                            modifier =
                                Modifier.clearAndSetSemantics {
                                    contentDescription = "Next rail item"
                                },
                        ) {
                            Text("+", style = TextStyle(fontSizeSp = 18f))
                        }
                    },
                    windowInsets = false,
                ) {
                    NavigationRailItem(
                        selected = railSelected == 0,
                        onClick = { railSelected = 0 },
                        icon = {
                            Text(
                                "⌂",
                                style = TextStyle(fontSizeSp = 18f),
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        },
                        label = { Text("Inbox") },
                    )
                    NavigationRailItem(
                        selected = railSelected == 1,
                        onClick = { railSelected = 1 },
                        icon = {
                            Text(
                                "★",
                                style = TextStyle(fontSizeSp = 18f),
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        },
                        label = { Text("Starred") },
                    )
                    NavigationRailItem(
                        selected = railSelected == 2,
                        onClick = { railSelected = 2 },
                        icon = {
                            Text(
                                "▤",
                                style = TextStyle(fontSizeSp = 18f),
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        },
                        label = { Text("Archive") },
                    )
                }
                Box(Modifier.weight(1f).fillMaxSize().padding(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("NavigationRail", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Selected: ${when (railSelected) { 0 -> "Inbox"
 1 -> "Starred"
 else -> "Archive" }}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // 2. ModalNavigationDrawer trigger card (opens a full-window modal overlay drawer).
        Surface(
            modifier = previewFrame,
            shape = RoundedCornerShape(12.dp),
            color = scheme.surfaceContainerLow,
        ) {
            Column(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Modal drawer: $drawerStatus · Item: ${when (drawerSelected) { 0 -> "Inbox"
 1 -> "Drafts"
 else -> "Trash" }}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        drawerStatus = "Opened"
                        drawerState.open()
                    }
                ) {
                    Text("Open modal drawer")
                }
            }
        }

        // 3. Adaptive NavigationSuiteScaffold preview (follows measured width on rotate, or manual
        // breakpoint override).
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = previewMode == SuitePreviewMode.Auto,
                    onClick = { previewMode = SuitePreviewMode.Auto },
                    label = { Text("Auto (${measuredWidthDp.toInt()} dp)") },
                )
                FilterChip(
                    selected = previewMode == SuitePreviewMode.Compact,
                    onClick = { previewMode = SuitePreviewMode.Compact },
                    label = { Text("Bar") },
                )
                FilterChip(
                    selected = previewMode == SuitePreviewMode.Medium,
                    onClick = { previewMode = SuitePreviewMode.Medium },
                    label = { Text("Rail") },
                )
                FilterChip(
                    selected = previewMode == SuitePreviewMode.Expanded,
                    onClick = { previewMode = SuitePreviewMode.Expanded },
                    label = { Text("Drawer") },
                )
            }
            Box(previewFrame.height(260.dp)) {
                NavigationSuiteScaffold(
                    navigationSuiteItems = {
                        item(
                            selected = suiteSelected == 0,
                            onClick = { suiteSelected = 0 },
                            icon = {
                                Text(
                                    "⌂",
                                    style = TextStyle(fontSizeSp = 18f),
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            },
                            label = { Text("Home") },
                            badge = { Badge { Text("3") } },
                        )
                        item(
                            selected = suiteSelected == 1,
                            onClick = { suiteSelected = 1 },
                            icon = {
                                Text(
                                    "⌕",
                                    style = TextStyle(fontSizeSp = 18f),
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            },
                            label = { Text("Explore") },
                        )
                        item(
                            selected = suiteSelected == 2,
                            onClick = { suiteSelected = 2 },
                            icon = {
                                Text(
                                    "★",
                                    style = TextStyle(fontSizeSp = 18f),
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            },
                            label = { Text("Library") },
                        )
                    },
                    layoutType = resolvedLayoutType(),
                    containerColor = scheme.surfaceContainerLowest,
                    windowInsets = false,
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "NavigationSuiteScaffold",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Chrome: ${layoutLabel(resolvedLayoutType())}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                        Text(
                            "Destination: ${when (suiteSelected) { 0 -> "Home"
 1 -> "Explore"
 else -> "Library" }}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    // Modal drawer hosted at gallery level; Overlay renders it full-window above the gallery.
    ModalNavigationDrawer(
        drawerContent = {
            ModalDrawerSheet {
                Text(
                    "Mail",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 16.dp),
                )
                NavigationDrawerItem(
                    label = { Text("Inbox") },
                    selected = drawerSelected == 0,
                    onClick = {
                        drawerSelected = 0
                        drawerStatus = "Selected Inbox"
                        drawerState.close()
                    },
                    modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                    icon = {
                        Text(
                            "⌂",
                            style = TextStyle(fontSizeSp = 18f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                    badge = { Text("12", style = MaterialTheme.typography.labelLarge) },
                )
                NavigationDrawerItem(
                    label = { Text("Drafts") },
                    selected = drawerSelected == 1,
                    onClick = {
                        drawerSelected = 1
                        drawerStatus = "Selected Drafts"
                        drawerState.close()
                    },
                    modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                    icon = {
                        Text(
                            "✎",
                            style = TextStyle(fontSizeSp = 18f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                )
                NavigationDrawerItem(
                    label = { Text("Trash") },
                    selected = drawerSelected == 2,
                    onClick = {
                        drawerSelected = 2
                        drawerStatus = "Selected Trash"
                        drawerState.close()
                    },
                    modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                    icon = {
                        Text(
                            "✕",
                            style = TextStyle(fontSizeSp = 18f),
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    },
                )
                HorizontalDivider(Modifier.padding(horizontal = 28.dp, vertical = 12.dp))
                Box(Modifier.padding(horizontal = 28.dp)) {
                    OutlinedButton(
                        onClick = {
                            drawerStatus = "Closed"
                            drawerState.close()
                        }
                    ) {
                        Text("Close drawer")
                    }
                }
            }
        },
        drawerState = drawerState,
        modifier = Modifier.size(0.dp),
        gesturesEnabled = true,
    ) {}
}
