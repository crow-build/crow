package crow.bench.e1

import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.IconTile
import crow.lens.Lens
import crow.lens.LensScaffold
import crow.lens.LensTheme
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.NavigationBar
import crow.lens.SegmentedControl
import crow.lens.Sheet
import crow.lens.TabBar
import crow.lens.TabItem
import crow.lens.ToolbarButton
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Album
import crow.symbols.rounded.ArrowBackIosNew
import crow.symbols.rounded.GridView
import crow.symbols.rounded.LibraryMusic
import crow.symbols.rounded.MusicNote
import crow.symbols.rounded.Search
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

private class Album(val id: Int, val title: String, val artist: String, val colors: List<Int>)

private val albums =
    List(40) { i ->
        val titles =
            listOf(
                "Glass Houses",
                "Liquid Light",
                "Midnight Rain",
                "Paper Planes",
                "Neon Tide",
                "Soft Focus",
                "Northern Lines",
                "Golden Hour",
            )
        val artists =
            listOf(
                "The Refractions",
                "Ada & The Lens",
                "Kotlin Kids",
                "Signal Theory",
                "Crow",
                "Run Once",
            )
        val palette =
            listOf(
                listOf(0xFFFF5F6D.toInt(), 0xFFFFC371.toInt()),
                listOf(0xFF7F00FF.toInt(), 0xFFE100FF.toInt()),
                listOf(0xFF00C9FF.toInt(), 0xFF92FE9D.toInt()),
                listOf(0xFFFC466B.toInt(), 0xFF3F5EFB.toInt()),
                listOf(0xFF11998E.toInt(), 0xFF38EF7D.toInt()),
                listOf(0xFFF7971E.toInt(), 0xFFFFD200.toInt()),
            )
        Album(i, titles[i % titles.size], artists[i % artists.size], palette[i % palette.size])
    }

/**
 * Lens navigation (docs/proposal/LENS.md): a large title that collapses into the bar as the list
 * scrolls under it (the bar's glass fading in), a floating glass tab bar, and "+" opening a glass
 * sheet with detents whose inner list hands its drag to the sheet at the top.
 */
@Ui
fun LensNavDemo(@Once onBack: () -> Unit) {
    var tab by signal(1)
    var sort by signal(0)
    val sheet = SheetState()
    LensTheme {
        LensScaffold(
            topBar = {
                NavigationBar(
                    "Library",
                    leading = {
                        ToolbarButton(onClick = onBack) {
                            Icon(Symbols.Rounded.ArrowBackIosNew, size = 20.dp)
                        }
                    },
                    trailing = {
                        ToolbarButton(onClick = { sheet.show() }) { Icon(Symbols.Rounded.Add) }
                    },
                )
            },
            bottomBar = {
                TabBar(
                    listOf(
                        TabItem("Home", Symbols.Rounded.MusicNote),
                        TabItem("Library", Symbols.Rounded.LibraryMusic),
                        TabItem("Browse", Symbols.Rounded.GridView),
                    ),
                    tab,
                    onSelect = { tab = it },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    action = { Icon(Symbols.Rounded.Search, size = 26.dp) },
                )
            },
        ) { padding ->
            LazyColumn(
                albums,
                key = { it.id },
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding,
            ) { album ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Box(
                        Modifier.size(64.dp)
                            .background(LinearGradient(album.colors), RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Symbols.Rounded.Album, size = 30.dp, tint = 0xFFFFFFFF.toInt())
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp, top = 10.dp)) {
                        Text(album.title, style = Lens.typography.headline)
                        Text(
                            album.artist,
                            style = Lens.typography.subheadline,
                            color = Lens.colors.secondaryLabel,
                        )
                    }
                }
            }
        }
        Sheet(sheet) {
            Column(Modifier.fillMaxSize()) {
                Text(
                    "New playlist",
                    style = Lens.typography.title2,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SegmentedControl(
                        listOf("Recent", "Artist", "Title"),
                        sort,
                        onSelect = { sort = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                VerticalScroll(Modifier.fillMaxWidth().weight(1f)) {
                    Column {
                        ListGroup(header = "Add songs") {
                            For(albums.take(14)) { album ->
                                ListRow(
                                    album.title,
                                    subtitle = album.artist,
                                    leading = {
                                        IconTile(Symbols.Rounded.MusicNote, album.colors[0])
                                    },
                                )
                            }
                        }
                        Box(Modifier.fillMaxWidth().padding(20.dp)) {
                            Button(
                                onClick = { sheet.hide() },
                                modifier = Modifier.fillMaxWidth(),
                                variant = ButtonVariant.GlassProminent,
                            ) {
                                Text("Create")
                            }
                        }
                    }
                }
            }
        }
    }
}
