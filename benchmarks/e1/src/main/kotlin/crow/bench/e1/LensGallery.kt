package crow.bench.e1

import crow.lens.AlertDialog
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.CardDescription
import crow.lens.CardTitle
import crow.lens.IconTile
import crow.lens.Lens
import crow.lens.LensColors
import crow.lens.LensTheme
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Menu
import crow.lens.MenuDivider
import crow.lens.MenuItem
import crow.lens.SegmentedControl
import crow.lens.Switch
import crow.lens.TabBar
import crow.lens.TabItem
import crow.lens.Toaster
import crow.lens.ToasterState
import crow.lens.Toolbar
import crow.lens.ToolbarButton
import crow.lens.ToolbarTitle
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.outlined.Cloud
import crow.symbols.outlined.Favorite
import crow.symbols.outlined.Home
import crow.symbols.outlined.Pets
import crow.symbols.outlined.PhotoCamera
import crow.symbols.outlined.RocketLaunch
import crow.symbols.rounded.ArrowBackIosNew
import crow.symbols.rounded.Bluetooth
import crow.symbols.rounded.Bolt
import crow.symbols.rounded.Cloud
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.DarkMode
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.GraphicEq
import crow.symbols.rounded.GridView
import crow.symbols.rounded.HardDrive
import crow.symbols.rounded.Home
import crow.symbols.rounded.IosShare
import crow.symbols.rounded.LibraryMusic
import crow.symbols.rounded.Mic
import crow.symbols.rounded.MoreHoriz
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Palette
import crow.symbols.rounded.Pause
import crow.symbols.rounded.Pets
import crow.symbols.rounded.PhotoCamera
import crow.symbols.rounded.PlayArrow
import crow.symbols.rounded.RocketLaunch
import crow.symbols.rounded.Search
import crow.symbols.rounded.Settings
import crow.symbols.rounded.Sync
import crow.symbols.rounded.Wifi
import crow.symbols.sharp.Cloud
import crow.symbols.sharp.Favorite
import crow.symbols.sharp.Home
import crow.symbols.sharp.Pets
import crow.symbols.sharp.PhotoCamera
import crow.symbols.sharp.RocketLaunch
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.SymbolEffect
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.WindowInsetsType
import crow.ui.anchor
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.weight
import crow.ui.windowInsetsPadding

private val accents =
    listOf(
        LensColors.Blue,
        LensColors.Indigo,
        LensColors.Purple,
        LensColors.Pink,
        0xFFFF9500.toInt(),
        LensColors.Mint,
    )

/**
 * Lens (docs/proposal/LENS.md): the design system of Liquid Glass and owned components, every
 * component on one screen over vivid content, with live dark mode and accent switching.
 */
@Ui
fun LensGallery(@Once onBack: () -> Unit) {
    var dark by signal(false)
    var accent by signal(LensColors.Blue)
    var tab by signal(0)
    var segment by signal(1)
    var wifi by signal(true)
    var bluetooth by signal(false)
    var menuOpen by signal(false)
    var alertOpen by signal(false)
    var last by signal("Nothing yet")
    var liked by signal(false)
    var iconSet by signal(0)
    var iconWeight by signal(1)
    var iconFill by signal(false)
    var pokes by signal(0)
    var playing by signal(false)
    var live by signal(true)
    val more = AnchorRef()
    val toaster = ToasterState()
    LensTheme(dark = dark, accent = accent) {
        Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
            VerticalScroll(Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxWidth()
                        .windowInsetsPadding(WindowInsetsType.SystemBars)
                        .padding(bottom = 120.dp)
                ) {
                    // A vivid header so the glass has something to bend.
                    Box(
                        Modifier.fillMaxWidth()
                            .padding(16.dp)
                            .height(200.dp)
                            .background(
                                LinearGradient(
                                    listOf(
                                        0xFF5856D6.toInt(),
                                        0xFFFF2D55.toInt(),
                                        0xFFFF9500.toInt(),
                                    )
                                ),
                                RoundedCornerShape(32.dp),
                            )
                    ) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Toolbar {
                                ToolbarButton(onClick = onBack) {
                                    Icon(Symbols.Rounded.ArrowBackIosNew, size = 20.dp)
                                }
                                ToolbarTitle("Lens")
                                ToolbarButton(
                                    onClick = { menuOpen = true },
                                    modifier = Modifier.anchor(more),
                                ) {
                                    Icon(Symbols.Rounded.MoreHoriz)
                                }
                            }
                            Row(
                                Modifier.padding(top = 70.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Button(
                                    onClick = { last = "Glass" },
                                    variant = ButtonVariant.Glass,
                                ) {
                                    Text("Glass")
                                }
                                Button(
                                    onClick = { last = "Prominent" },
                                    variant = ButtonVariant.GlassProminent,
                                ) {
                                    Text("Prominent")
                                }
                                Button(
                                    onClick = {
                                        liked = !liked
                                        last = "Like"
                                    },
                                    variant = ButtonVariant.Glass,
                                    size = ButtonSize.Icon,
                                ) {
                                    Icon(
                                        Symbols.Rounded.Favorite,
                                        tint = if (liked) 0xFFFF2D55.toInt() else Lens.colors.label,
                                        style =
                                            if (liked) SymbolStyle.Filled else SymbolStyle.Regular,
                                        effect = SymbolEffect.Bounce,
                                        trigger = liked,
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        "Last tap: $last",
                        style = Lens.typography.footnote,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    )

                    ListGroup(header = "Appearance") {
                        ListRow(
                            "Dark mode",
                            leading = { IconTile(Symbols.Rounded.DarkMode, 0xFF5856D6.toInt()) },
                            trailing = { Switch(dark, onCheckedChange = { dark = it }) },
                        )
                        ListRow(
                            "Accent",
                            divider = false,
                            leading = { IconTile(Symbols.Rounded.Palette, accent) },
                            trailing = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (c in accents) Box(
                                        Modifier.size(22.dp).background(c, CircleShape).clickable {
                                            accent = c
                                        }
                                    )
                                }
                            },
                        )
                    }

                    LensFieldsSection()

                    ListGroup(header = "Buttons") {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { last = "Default" }) { Text("Default") }
                                Button(
                                    onClick = { last = "Secondary" },
                                    variant = ButtonVariant.Secondary,
                                ) {
                                    Text("Secondary")
                                }
                            }
                            Row(
                                Modifier.padding(top = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = { last = "Outline" },
                                    variant = ButtonVariant.Outline,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Outline")
                                }
                                Button(
                                    onClick = { last = "Ghost" },
                                    variant = ButtonVariant.Ghost,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Ghost")
                                }
                                Button(
                                    onClick = { last = "Link" },
                                    variant = ButtonVariant.Link,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Link")
                                }
                                Button(
                                    onClick = { alertOpen = true },
                                    variant = ButtonVariant.Destructive,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Delete")
                                }
                            }
                        }
                    }

                    ListGroup(
                        header = "Controls",
                        footer = "The switch's thumb turns into a glass lens while you hold it.",
                    ) {
                        Box(Modifier.fillMaxWidth().padding(16.dp)) {
                            SegmentedControl(
                                listOf("Day", "Week", "Month", "Year"),
                                segment,
                                onSelect = { segment = it },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        ListRow(
                            "Wi-Fi",
                            leading = { IconTile(Symbols.Rounded.Wifi, 0xFF007AFF.toInt()) },
                            trailing = { Switch(wifi, onCheckedChange = { wifi = it }) },
                        )
                        ListRow(
                            "Bluetooth",
                            divider = false,
                            leading = { IconTile(Symbols.Rounded.Bluetooth, 0xFF007AFF.toInt()) },
                            trailing = { Switch(bluetooth, onCheckedChange = { bluetooth = it }) },
                        )
                    }

                    LensToastsSection(toaster, onStatus = { last = it })

                    LensControls2Section()

                    ListGroup(
                        header = "Icons",
                        footer =
                            "3,893 Material Symbols in three styles, plus Crow's soft style for any of them. Tap the row to replay the effects; tap play to swap symbols.",
                    ) {
                        Box(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp)
                        ) {
                            SegmentedControl(
                                listOf("Rounded", "Outlined", "Sharp"),
                                iconSet,
                                onSelect = { iconSet = it },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Box(Modifier.fillMaxWidth().padding(16.dp)) {
                            SegmentedControl(
                                listOf("Thin", "Regular", "Bold", "Soft"),
                                iconWeight,
                                onSelect = { iconWeight = it },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            for (i in 0 until 6) {
                                Icon(
                                    gallerySymbol(i, iconSet),
                                    size = 34.dp,
                                    tint = Lens.colors.accent,
                                    style =
                                        when (iconWeight) {
                                            0 ->
                                                SymbolStyle(
                                                    weight = 150f,
                                                    fill = if (iconFill) 1f else 0f,
                                                )
                                            2 ->
                                                SymbolStyle(
                                                    weight = 700f,
                                                    fill = if (iconFill) 1f else 0f,
                                                )
                                            3 ->
                                                SymbolStyle.Soft.copy(
                                                    fill = if (iconFill) 1f else 0f
                                                )
                                            else -> SymbolStyle(fill = if (iconFill) 1f else 0f)
                                        },
                                )
                            }
                        }
                        ListRow(
                            "Filled",
                            trailing = { Switch(iconFill, onCheckedChange = { iconFill = it }) },
                        )
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { pokes++ }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Icon(
                                Symbols.Rounded.Notifications,
                                size = 32.dp,
                                effect = SymbolEffect.Bounce,
                                trigger = pokes,
                            )
                            Icon(
                                Symbols.Rounded.Bolt,
                                size = 32.dp,
                                tint = Lens.colors.orange,
                                effect = SymbolEffect.Wiggle,
                                trigger = pokes,
                            )
                            Icon(
                                Symbols.Rounded.Sync,
                                size = 32.dp,
                                tint = Lens.colors.green,
                                effect = SymbolEffect.Spin,
                                trigger = pokes,
                            )
                            Icon(
                                Symbols.Rounded.Mic,
                                size = 32.dp,
                                tint = Lens.colors.red,
                                effect = SymbolEffect.Pulse,
                                active = live,
                            )
                            Icon(
                                Symbols.Rounded.GraphicEq,
                                size = 32.dp,
                                tint = Lens.colors.accent,
                                effect = SymbolEffect.Breathe,
                                active = live,
                            )
                            Box(
                                Modifier.size(32.dp).clickable { playing = !playing },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    if (playing) Symbols.Rounded.Pause
                                    else Symbols.Rounded.PlayArrow,
                                    size = 32.dp,
                                )
                            }
                        }
                    }
                    ListGroup(header = "Lists") {
                        ListRow(
                            "General",
                            onClick = { last = "General" },
                            leading = { IconTile(Symbols.Rounded.Settings, 0xFF8E8E93.toInt()) },
                        )
                        ListRow(
                            "Notifications",
                            subtitle = "Banners, sounds, badges",
                            onClick = { last = "Notifications" },
                            leading = {
                                IconTile(Symbols.Rounded.Notifications, 0xFFFF3B30.toInt())
                            },
                        )
                        ListRow(
                            "Storage",
                            divider = false,
                            trailing = { Text("64 GB") },
                            leading = { IconTile(Symbols.Rounded.HardDrive, 0xFF34C759.toInt()) },
                        )
                    }

                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Card {
                            Row(Modifier.fillMaxWidth()) {
                                Column(Modifier.weight(1f)) {
                                    CardTitle("Crow 0.1")
                                    CardDescription(
                                        "Signals, a renderer of its own, and glass that bends."
                                    )
                                }
                                Badge("New")
                            }
                            Row(
                                Modifier.padding(top = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Badge("Kotlin", BadgeVariant.Secondary)
                                Badge("Android", BadgeVariant.Outline)
                                Badge("Beta", BadgeVariant.Destructive)
                            }
                        }
                    }
                }
            }
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsetsType.SystemBars)) {
                Box(Modifier.fillMaxWidth().weight(1f))
                TabBar(
                    listOf(
                        TabItem("Home", Symbols.Rounded.Home),
                        TabItem("Browse", Symbols.Rounded.GridView),
                        TabItem("Library", Symbols.Rounded.LibraryMusic),
                    ),
                    tab,
                    onSelect = { tab = it },
                    navigationBarInsets = false, // the column already pads by the system bars
                    action = { Icon(Symbols.Rounded.Search, size = 26.dp) },
                )
            }
            Menu(menuOpen, more, onDismissRequest = { menuOpen = false }) {
                MenuItem(
                    "Share",
                    onClick = {
                        menuOpen = false
                        last = "Share"
                    },
                    icon = Symbols.Rounded.IosShare,
                )
                MenuItem(
                    "Duplicate",
                    onClick = {
                        menuOpen = false
                        last = "Duplicate"
                    },
                    icon = Symbols.Rounded.ContentCopy,
                )
                MenuDivider()
                MenuItem(
                    "Delete",
                    onClick = {
                        menuOpen = false
                        alertOpen = true
                    },
                    icon = Symbols.Rounded.Delete,
                    destructive = true,
                )
            }
            AlertDialog(
                alertOpen,
                onDismissRequest = { alertOpen = false },
                title = "Delete this draft?",
                message = "You can't undo this.",
                confirm = "Delete",
                onConfirm = {
                    alertOpen = false
                    last = "Deleted"
                },
                destructive = true,
            )
            Toaster(toaster, modifier = Modifier.padding(bottom = 76.dp))
        }
    }
}

/** The icon section's six symbols in the chosen style (0 Rounded, 1 Outlined, 2 Sharp). */
private fun gallerySymbol(i: Int, set: Int): Symbol =
    when (set) {
        1 ->
            listOf(
                Symbols.Outlined.Home,
                Symbols.Outlined.Favorite,
                Symbols.Outlined.PhotoCamera,
                Symbols.Outlined.Pets,
                Symbols.Outlined.Cloud,
                Symbols.Outlined.RocketLaunch,
            )[i]
        2 ->
            listOf(
                Symbols.Sharp.Home,
                Symbols.Sharp.Favorite,
                Symbols.Sharp.PhotoCamera,
                Symbols.Sharp.Pets,
                Symbols.Sharp.Cloud,
                Symbols.Sharp.RocketLaunch,
            )[i]
        else ->
            listOf(
                Symbols.Rounded.Home,
                Symbols.Rounded.Favorite,
                Symbols.Rounded.PhotoCamera,
                Symbols.Rounded.Pets,
                Symbols.Rounded.Cloud,
                Symbols.Rounded.RocketLaunch,
            )[i]
    }
