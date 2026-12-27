package crow.bench.glasslab

import android.app.Activity
import android.os.Bundle
import crow.lens.LensGlass
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.GlassGroup
import crow.ui.GlassStyle
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.enableEdgeToEdge
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.padding
import crow.ui.setContent
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight

/**
 * Crow flavor of Glass Lab: 400-row list of image + text rows scrolling under six Liquid Glass
 * surfaces (navigation bar, floating panel, 3-button grouped toolbar, two floating buttons, and
 * floating tab bar), using Crow's zero-wiring `Modifier.glass` and `GlassGroup`.
 */
class GlassLabActivity : Activity() {
    private lateinit var recorder: FrameMetricsRecorder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        recorder = FrameMetricsRecorder(this, "crow").also { it.start() }
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        // -e glass chrome: the same scene with the glass of Lens's bars instead of the comparison's.
        val chrome = intent.getStringExtra("glass") == "chrome"
        val glass = if (chrome) LensGlass.Chrome else LabGlassStyle
        val panel = if (chrome) LensGlass.Chrome else LabPanelStyle
        host.setContent { CrowGlassLabScreen(glass, panel) }
    }

    override fun onDestroy() {
        recorder.stop()
        super.onDestroy()
    }
}

private val LabGlassStyle =
    GlassStyle(
        blur = 12.dp,
        refractionHeight = 16.dp,
        refractionAmount = 28.dp,
        tint = 0x26FFFFFF,
        rim = 0x99FFFFFF.toInt(),
    )

private val LabPanelStyle =
    GlassStyle(
        blur = 14.dp,
        refractionHeight = 14.dp,
        refractionAmount = 20.dp,
        tint = 0x33FFFFFF,
        rim = 0x99FFFFFF.toInt(),
    )

@Ui
private fun CrowGlassLabScreen(@Once glass: GlassStyle, @Once panel: GlassStyle) {
    val rows = SceneData.rows
    Box(Modifier.fillMaxSize().background(0xFFEAECEF.toInt())) {
        // 400-row scrolling list of artwork + text rows.
        LazyColumn(
            items = rows,
            key = { it.index },
            modifier = Modifier.fillMaxSize(),
        ) { row ->
            Row(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .background(row.cardTint, RoundedCornerShape(16.dp))
                    .padding(all = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(64.dp)
                        .background(row.accent, RoundedCornerShape(12.dp))
                        .drawBehind {
                            canvas.drawBitmap(
                                row.artwork,
                                null,
                                android.graphics.RectF(0f, 0f, width, height),
                                null,
                            )
                        }
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        row.title,
                        style =
                            TextStyle(
                                fontSizeSp = 15f,
                                fontWeight = FontWeight.Bold,
                                color = 0xFF14161A.toInt(),
                            ),
                    )
                    Text(
                        row.subtitle,
                        style = TextStyle(fontSizeSp = 12f, color = 0xFF4F5665.toInt()),
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Text(
                    row.badge,
                    style =
                        TextStyle(
                            fontSizeSp = 12f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFFFFFFFF.toInt(),
                        ),
                    modifier =
                        Modifier.background(row.accent, RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        // Surface 1: Top navigation bar.
        Box(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .height(56.dp)
                    .glass(glass, RoundedCornerShape(28.dp))
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Glass Lab · Crow",
                    style =
                        TextStyle(
                            fontSizeSp = 17f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF14161A.toInt(),
                        ),
                )
                Text(
                    "400 rows",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.Medium,
                            color = 0xFF333945.toInt(),
                        ),
                )
            }
        }

        // Surface 2: Upper floating panel.
        Box(
            Modifier.fillMaxSize().statusBarsPadding().padding(top = 78.dp, end = 16.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Column(
                Modifier.size(width = 188.dp, height = 74.dp)
                    .glass(panel, RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Text(
                    "Live Panel",
                    style =
                        TextStyle(
                            fontSizeSp = 14f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF14161A.toInt(),
                        ),
                )
                Text(
                    "6 glass surfaces",
                    style = TextStyle(fontSizeSp = 12f, color = 0xFF333945.toInt()),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        // Surface 3: Toolbar of three grouped buttons (bottom-left above tab bar).
        Box(
            Modifier.fillMaxSize().navigationBarsPadding().padding(start = 16.dp, bottom = 84.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            GlassGroup(style = glass) {
                Row(
                    Modifier.height(48.dp)
                        .glass(glass, RoundedCornerShape(24.dp))
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Edit",
                        style =
                            TextStyle(
                                fontSizeSp = 13f,
                                fontWeight = FontWeight.Medium,
                                color = 0xFF14161A.toInt(),
                            ),
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                    Text(
                        "Share",
                        style =
                            TextStyle(
                                fontSizeSp = 13f,
                                fontWeight = FontWeight.Medium,
                                color = 0xFF14161A.toInt(),
                            ),
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                    Text(
                        "More",
                        style =
                            TextStyle(
                                fontSizeSp = 13f,
                                fontWeight = FontWeight.Medium,
                                color = 0xFF14161A.toInt(),
                            ),
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                }
            }
        }

        // Surfaces 4 & 5: Two floating buttons (bottom-right above tab bar).
        Box(
            Modifier.fillMaxSize().navigationBarsPadding().padding(end = 16.dp, bottom = 84.dp),
            contentAlignment = Alignment.BottomEnd,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(52.dp).glass(glass, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "★",
                        style =
                            TextStyle(
                                fontSizeSp = 20f,
                                fontWeight = FontWeight.Bold,
                                color = 0xFF14161A.toInt(),
                            ),
                    )
                }
                Box(
                    Modifier.size(52.dp).glass(glass, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "+",
                        style =
                            TextStyle(
                                fontSizeSp = 24f,
                                fontWeight = FontWeight.Bold,
                                color = 0xFF14161A.toInt(),
                            ),
                    )
                }
            }
        }

        // Surface 6: Floating bottom tab bar.
        Box(
            Modifier.fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .height(60.dp)
                    .glass(glass, RoundedCornerShape(30.dp))
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Explore",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF14161A.toInt(),
                        ),
                )
                Text(
                    "Library",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.Medium,
                            color = 0xFF333945.toInt(),
                        ),
                )
                Text(
                    "Search",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.Medium,
                            color = 0xFF333945.toInt(),
                        ),
                )
                Text(
                    "Profile",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.Medium,
                            color = 0xFF333945.toInt(),
                        ),
                )
            }
        }
    }
}
