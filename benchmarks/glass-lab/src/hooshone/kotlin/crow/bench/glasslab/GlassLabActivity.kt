package crow.bench.glasslab

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import one.hoosh.glass.GlassStyle
import one.hoosh.glass.glassSource
import one.hoosh.glass.liquidGlass
import one.hoosh.glass.rememberGlassBackdrop

/**
 * HooshOne flavor of Glass Lab: identical 400-row scene + six glass surfaces using HooshOne's
 * `one.hoosh.glass` copied unchanged from commit `acd7d0582b546a82109059392020f56e91260d1d`.
 */
class GlassLabActivity : ComponentActivity() {
    private lateinit var recorder: FrameMetricsRecorder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        recorder = FrameMetricsRecorder(this, "hooshone").also { it.start() }
        setContent { HooshOneGlassLabScreen() }
    }

    override fun onDestroy() {
        recorder.stop()
        super.onDestroy()
    }
}

private val HooshStyle =
    GlassStyle(
        blur = 12.dp,
        refractionHeight = 16.dp,
        refractionAmount = 28.dp,
        tint = Color(0x26FFFFFF),
        rim = Color(0x99FFFFFF),
    )

private val HooshPanelStyle =
    GlassStyle(
        blur = 14.dp,
        refractionHeight = 14.dp,
        refractionAmount = 20.dp,
        tint = Color(0x33FFFFFF),
        rim = Color(0x99FFFFFF),
    )

@Composable
private fun HooshOneGlassLabScreen() {
    val rows = remember { SceneData.rows }
    val backdrop = rememberGlassBackdrop(Color(0xFFEAECEF))

    Box(Modifier.fillMaxSize().background(Color(0xFFEAECEF))) {
        LazyColumn(Modifier.fillMaxSize().glassSource(backdrop)) {
            items(rows, key = { it.index }) { row ->
                val image = remember(row.artwork) { row.artwork.asImageBitmap() }
                Row(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .background(Color(row.cardTint), RoundedCornerShape(16.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        bitmap = image,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)),
                    )
                    Column(Modifier.weight(1f)) {
                        BasicText(
                            row.title,
                            style =
                                TextStyle(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF14161A),
                                ),
                        )
                        BasicText(
                            row.subtitle,
                            style = TextStyle(fontSize = 12.sp, color = Color(0xFF4F5665)),
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                    BasicText(
                        row.badge,
                        style =
                            TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            ),
                        modifier =
                            Modifier.background(Color(row.accent), RoundedCornerShape(12.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Surface 1: Top navigation bar.
        Row(
            Modifier.align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .fillMaxWidth()
                .height(56.dp)
                .liquidGlass(backdrop, RoundedCornerShape(28.dp), HooshStyle)
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "Glass Lab · HooshOne",
                style =
                    TextStyle(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF14161A),
                    ),
            )
            BasicText(
                "400 rows",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF333945),
                    ),
            )
        }

        // Surface 2: Upper floating panel.
        Column(
            Modifier.align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 78.dp, end = 16.dp)
                .size(width = 188.dp, height = 74.dp)
                .liquidGlass(backdrop, RoundedCornerShape(22.dp), HooshPanelStyle)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            BasicText(
                "Live Panel",
                style =
                    TextStyle(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF14161A),
                    ),
            )
            BasicText(
                "6 glass surfaces",
                style = TextStyle(fontSize = 12.sp, color = Color(0xFF333945)),
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // Surface 3: Toolbar of three grouped buttons.
        Row(
            Modifier.align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 16.dp, bottom = 84.dp)
                .height(48.dp)
                .liquidGlass(backdrop, RoundedCornerShape(24.dp), HooshStyle)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "Edit",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF14161A),
                    ),
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            BasicText(
                "Share",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF14161A),
                    ),
                modifier = Modifier.padding(horizontal = 10.dp),
            )
            BasicText(
                "More",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF14161A),
                    ),
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }

        // Surfaces 4 & 5: Two floating buttons.
        Column(
            Modifier.align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 84.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(52.dp).liquidGlass(backdrop, CircleShape, HooshStyle),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    "★",
                    style =
                        TextStyle(
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF14161A),
                        ),
                )
            }
            Box(
                Modifier.size(52.dp).liquidGlass(backdrop, CircleShape, HooshStyle),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    "+",
                    style =
                        TextStyle(
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF14161A),
                        ),
                )
            }
        }

        // Surface 6: Floating bottom tab bar.
        Row(
            Modifier.align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .fillMaxWidth()
                .height(60.dp)
                .liquidGlass(backdrop, RoundedCornerShape(30.dp), HooshStyle)
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                "Explore",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF14161A),
                    ),
            )
            BasicText(
                "Library",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF333945),
                    ),
            )
            BasicText(
                "Search",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF333945),
                    ),
            )
            BasicText(
                "Profile",
                style =
                    TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF333945),
                    ),
            )
        }
    }
}
