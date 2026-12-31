package crow.bench.glasslab

import android.app.Activity
import android.os.Bundle
import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.LensScaffold
import crow.lens.LensTheme
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Menu
import crow.lens.MenuDivider
import crow.lens.MenuItem
import crow.lens.NavigationBar
import crow.lens.Popover
import crow.lens.ProgressBar
import crow.lens.SearchField
import crow.lens.SegmentedControl
import crow.lens.Sheet
import crow.lens.Slider
import crow.lens.Stepper
import crow.lens.Switch
import crow.lens.SwitchRow
import crow.lens.TabBar
import crow.lens.TabItem
import crow.lens.ToolbarButton
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.Home
import crow.symbols.rounded.MoreHoriz
import crow.symbols.rounded.MusicNote
import crow.symbols.rounded.Person
import crow.symbols.rounded.Search
import crow.symbols.rounded.Share
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.GlassStyle
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.enableEdgeToEdge
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.padding
import crow.ui.setContent
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight

/**
 * Lens's components on the pages of the iOS reference app they are compared with (LENS.md §17):
 * the same controls, content and test pattern, so two screenshots or recordings lie side by side.
 */
class ComponentsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        val page = intent.getStringExtra("page") ?: "tabs"
        val dark = intent.getBooleanExtra("dark", false)
        host.setContent {
            LensTheme(dark = dark, accent = if (dark) 0xFF0091FF.toInt() else 0xFF0088FF.toInt()) {
                Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
                    LocalContentColor(derived { Lens.colors.label }) { Page(page) }
                }
            }
        }
    }
}

@Ui
private fun Page(@Once page: String) {
    when (page) {
        "buttons" -> Buttons()
        "controls" -> Controls()
        "list" -> Lists()
        "glass" -> Glass()
        "sheet" -> Sheets()
        "fields" -> Fields()
        else -> Tabs()
    }
}

private fun hue(i: Int, s: Float, v: Float) =
    android.graphics.Color.HSVToColor(floatArrayOf((i % 12) * 30f, s, v))

@Ui
private fun Tracks(@Once padding: PaddingValues) {
    LazyColumn((0 until 40).toList(), key = { it }, Modifier.fillMaxSize(), contentPadding = padding) { i ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(72.dp)
                    .background(
                        Brush.linearGradient(listOf(hue(i, 0.8f, 0.95f), hue(i + 4, 0.9f, 0.7f))),
                        RoundedCornerShape(12.dp),
                    )
            )
            Column {
                Text("Track number $i", style = Lens.typography.headline)
                LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                    Text("Artist ${i * 7 % 13} · 3:${10 + i}", style = Lens.typography.subheadline)
                }
            }
        }
    }
}

@Ui
private fun Tabs() {
    var tab by signal(0)
    var open by signal(false)
    val more = AnchorRef()
    LensScaffold(
        topBar = {
            NavigationBar(
                "Library",
                trailing = {
                    ToolbarButton(onClick = {}) { Icon(Symbols.Rounded.Add, size = 26.dp) }
                    ToolbarButton(onClick = { open = true }, Modifier.anchor(more)) {
                        Icon(Symbols.Rounded.MoreHoriz, size = 26.dp)
                    }
                },
            )
        },
        bottomBar = {
            TabBar(
                listOf(
                    TabItem("Home", Symbols.Rounded.Home),
                    TabItem("Listen", Symbols.Rounded.MusicNote),
                    TabItem("Saved", Symbols.Rounded.Favorite),
                    TabItem("Profile", Symbols.Rounded.Person),
                ),
                tab,
                onSelect = { tab = it },
            )
        },
    ) { padding ->
        Tracks(padding)
    }
    Menu(open, more, onDismissRequest = { open = false }) {
        MenuItem("Share", onClick = { open = false }, icon = Symbols.Rounded.Share)
        MenuItem("Rename", onClick = { open = false }, icon = Symbols.Rounded.Edit)
        MenuItem("Duplicate", onClick = { open = false }, icon = Symbols.Rounded.ContentCopy)
        MenuDivider()
        MenuItem("Delete", onClick = { open = false }, icon = Symbols.Rounded.Delete, destructive = true)
    }
}

@Ui
private fun Buttons() {
    Column(
        Modifier.fillMaxSize().statusBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Button(onClick = {}) { Text("Default") }
        Button(onClick = {}, variant = ButtonVariant.Secondary) { Text("Secondary") }
        Button(onClick = {}, variant = ButtonVariant.Outline) { Text("Outline") }
        Button(onClick = {}, variant = ButtonVariant.Ghost) { Text("Ghost") }
        Button(onClick = {}, variant = ButtonVariant.Destructive) { Text("Destructive") }
        Button(onClick = {}, size = ButtonSize.Lg) { Text("Large") }
        Button(onClick = {}, Modifier.fillMaxWidth(), size = ButtonSize.Lg) { Text("Full width") }
        Button(onClick = {}, enabled = false) { Text("Disabled") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {}, variant = ButtonVariant.Glass) { Text("Glass") }
            Button(onClick = {}, variant = ButtonVariant.GlassProminent) { Text("Glass prominent") }
            Button(onClick = {}, variant = ButtonVariant.Glass, size = ButtonSize.Icon) {
                Icon(Symbols.Rounded.Favorite, size = 24.dp)
            }
        }
    }
}

@Ui
private fun Controls() {
    var on by signal(true)
    var off by signal(false)
    var v by signal(0.4f)
    var seg by signal(0)
    var n by signal(3)
    Column(
        Modifier.fillMaxSize().statusBarsPadding().verticalScroll(ScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Wi-Fi", modifier = Modifier.weight(1f), style = Lens.typography.body)
            Switch(on, { on = it }, tint = Lens.colors.green)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Airplane", modifier = Modifier.weight(1f), style = Lens.typography.body)
            Switch(off, { off = it }, tint = Lens.colors.green)
        }
        Slider(v, { v = it }, Modifier.fillMaxWidth())
        SegmentedControl(
            listOf("Day", "Week", "Month", "Year"),
            seg,
            onSelect = { seg = it },
            Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Count $n", modifier = Modifier.weight(1f), style = Lens.typography.body)
            Stepper(n, { n = it })
        }
        ProgressBar(progress = { v }, modifier = Modifier.fillMaxWidth())
    }
}

@Ui
private fun Lists() {
    var on by signal(true)
    LensScaffold(topBar = { NavigationBar("Settings") }) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(ScrollState()).padding(padding)) {
            ListGroup(header = "Network") {
                SwitchRow("Airplane Mode", on, { on = it })
                ListRow("Wi-Fi", onClick = {})
                ListRow("Bluetooth", onClick = {}, divider = false)
            }
            ListGroup(footer = "Swipe a row for its actions.") {
                for (i in 0 until 30) ListRow("Row $i", divider = i < 29)
            }
        }
    }
}

@Ui
private fun Stripes() {
    Box(
        Modifier.fillMaxSize().drawBehind {
            val d = density
            drawRect(0xFFFFFFFF.toInt())
            for (i in 0..(width / (20 * d)).toInt())
                drawRect(0xFF000000.toInt(), i * 20 * d, 0f, (i * 20 + 10) * d, height)
            val bars = intArrayOf(0xFFFF383C.toInt(), 0xFF34C759.toInt(), 0xFF0088FF.toInt(), 0xFFFFCC00.toInt())
            for (i in 0..(height / (24 * d)).toInt())
                drawRect(bars[i % 4], 0f, i * 24 * d, width / 2, (i * 24 + 4) * d)
        }
    )
}

@Ui
private fun Glass() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Stripes()
        Column(
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val chrome = Lens.glass.chrome
            Pill("Regular", chrome.copy(interactive = false))
            Pill("Clear", GlassStyle.Clear)
            Pill("Interactive", chrome)
            Pill("Tint", LensGlass.prominent(Lens.colors.accent))
            Box(Modifier.size(300.dp, 140.dp).glass(chrome, RoundedCornerShape(34.dp)))
            Box(Modifier.size(300.dp, 100.dp).glass(GlassStyle.Clear, RoundedCornerShape(34.dp)))
            Box(Modifier.size(56.dp).glass(chrome, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Symbols.Rounded.Add, size = 24.dp, tint = Lens.colors.accent)
            }
        }
    }
}

@Ui
private fun Pill(@Once text: String, @Once style: GlassStyle) {
    Box(Modifier.glass(style, RoundedCornerShape(27.dp)).padding(horizontal = 30.dp, vertical = 16.dp)) {
        Text(text, style = Lens.typography.body)
    }
}

@Ui
private fun Sheets() {
    val sheet = SheetState(listOf(SheetDetent.Medium, SheetDetent.Large))
    var alert by signal(false)
    var pop by signal(false)
    val anchor = AnchorRef()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Tracks(PaddingValues(top = 60.dp))
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Button({ sheet.show() }, variant = ButtonVariant.GlassProminent) { Text("Sheet") }
            Button({ alert = true }, variant = ButtonVariant.GlassProminent) { Text("Alert") }
            Button({ pop = true }, Modifier.anchor(anchor), ButtonVariant.GlassProminent) { Text("Popover") }
        }
    }
    Sheet(sheet) {
        Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
            Text("Sheet", style = Lens.typography.title2)
        }
    }
    AlertDialog(
        alert,
        { alert = false },
        "Delete track?",
        "This can't be undone.",
        "Delete",
        { alert = false },
        destructive = true,
    )
    Popover(pop, { pop = false }, anchor) { Text("A little popover", style = Lens.typography.body) }
}

@Ui
private fun Fields() {
    LensScaffold(topBar = { NavigationBar("Fields") }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
            SearchField(signal(""), Modifier.fillMaxWidth())
        }
    }
}
