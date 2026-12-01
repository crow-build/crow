package crow.bench.e1

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.GlassGroup
import crow.ui.GlassStyle
import crow.ui.LazyColumn
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.WindowInsetsType
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import crow.ui.windowInsetsPadding

private val CardTitle =
    TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Bold, color = 0xFFFFFFFF.toInt())
private val CardBody = TextStyle(fontSizeSp = 15f, color = 0xE6FFFFFF.toInt())
private val GlassLabel =
    TextStyle(fontSizeSp = 17f, fontWeight = FontWeight.SemiBold, color = 0xFF111114.toInt())
private val TabLabel =
    TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium, color = 0xFF111114.toInt())

private val palettes =
    listOf(
        listOf(0xFFFF5F6D.toInt(), 0xFFFFC371.toInt()),
        listOf(0xFF7F00FF.toInt(), 0xFFE100FF.toInt()),
        listOf(0xFF00C9FF.toInt(), 0xFF92FE9D.toInt()),
        listOf(0xFFFC466B.toInt(), 0xFF3F5EFB.toInt()),
        listOf(0xFF11998E.toInt(), 0xFF38EF7D.toInt()),
        listOf(0xFFF7971E.toInt(), 0xFFFFD200.toInt()),
    )

/**
 * The glass engine (docs/proposal/LENS.md): glass over vivid content that scrolls beneath it, with
 * no backdrop wiring anywhere. The toolbar is one glass group, so its pieces melt into one liquid
 * bar; "⋯" morphs into a wider menu capsule grown out of it; two lenses flow apart and back
 * together; the tab bar and "+" melt and swell under the finger. The light follows the tilt.
 */
@Ui
fun GlassDemo(@Once onBack: () -> Unit) {
    var tab by signal(0)
    var menu by signal(false)
    var together by signal(false)
    val chrome = GlassStyle.Regular.copy(interactive = true)
    Box(Modifier.fillMaxSize().background(0xFFF2F2F7.toInt())) {
        LazyColumn(
            (0 until 30).toList(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 120.dp, bottom = 140.dp),
        ) { i ->
            val colors = palettes[i % palettes.size]
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .height(180.dp)
                    .background(LinearGradient(colors), RoundedCornerShape(28.dp))
                    .padding(24.dp)
            ) {
                Text("Card ${i + 1}", style = CardTitle)
                Text(
                    "Content scrolls under the glass and bends at its rim.",
                    style = CardBody,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsetsType.SystemBars)) {
            // The toolbar: three glass pieces in one group, melted into one liquid bar.
            GlassGroup(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                style = chrome,
                spacing = 14.dp,
            ) {
                Row(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.size(48.dp).glass(shape = CircleShape).clickable { onBack() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("←", style = GlassLabel)
                    }
                    Box(
                        Modifier.weight(1f)
                            .padding(horizontal = 8.dp)
                            .height(48.dp)
                            .glass(shape = RoundedCornerShape(24.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Liquid Glass", style = GlassLabel)
                    }
                    if (menu) {
                        // Grows out of the "⋯" circle: the same id in the same group.
                        Row(
                            Modifier.height(48.dp)
                                .glass(shape = RoundedCornerShape(24.dp), id = "menu")
                                .padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(
                                "Edit",
                                style = TabLabel,
                                modifier = Modifier.clickable { menu = false },
                            )
                            Text(
                                "Share",
                                style = TabLabel,
                                modifier = Modifier.clickable { menu = false },
                            )
                            Text(
                                "Done",
                                style = TabLabel,
                                modifier = Modifier.clickable { menu = false },
                            )
                        }
                    } else {
                        Box(
                            Modifier.size(48.dp).glass(shape = CircleShape, id = "menu").clickable {
                                menu = true
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("⋯", style = GlassLabel)
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f))
            // Two lenses that flow apart and back together.
            GlassGroup(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                style = GlassStyle.Lens.copy(interactive = true),
                spacing = 28.dp,
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    Box(
                        Modifier.size(72.dp).glass(shape = CircleShape).clickable {
                            together = !together
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (together) "↔" else "→", style = GlassLabel)
                    }
                    Box(Modifier.width { (if (together) 0 else 120).dp })
                    Box(
                        Modifier.size(72.dp).glass(shape = CircleShape).clickable {
                            together = !together
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (together) "↔" else "←", style = GlassLabel)
                    }
                }
            }
            // The floating tab bar and "+", melted where they meet; both swell under the finger.
            GlassGroup(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                style = chrome,
                spacing = 18.dp,
            ) {
                Row(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.weight(1f)
                            .height(64.dp)
                            .glass(shape = RoundedCornerShape(32.dp))
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        for ((index, label) in listOf("Home", "Search", "Library").withIndex()) {
                            Box(
                                Modifier.weight(1f).height(64.dp).clickable { tab = index },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(if (tab == index) "● $label" else label, style = TabLabel)
                            }
                        }
                    }
                    Box(
                        Modifier.padding(start = 10.dp).size(64.dp).glass(shape = CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("+", style = GlassLabel)
                    }
                }
            }
        }
    }
}
