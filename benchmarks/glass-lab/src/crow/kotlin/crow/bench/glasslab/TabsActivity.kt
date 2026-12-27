package crow.bench.glasslab

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import crow.lens.LensTheme
import crow.lens.SegmentedControl
import crow.lens.TabBar
import crow.lens.TabItem
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.Home
import crow.symbols.rounded.MusicNote
import crow.symbols.rounded.Person
import crow.symbols.rounded.Search
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.enableEdgeToEdge
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.padding
import crow.ui.setContent
import java.io.File

/** Lens's tab bar over a chosen picture, for judging the glass itself and timing its lens. */
class TabsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        val scene = intent.getStringExtra("scene") ?: "grid"
        val picture =
            if (scene == "file")
                BitmapFactory.decodeFile(File(getExternalFilesDir(null), "scene.png").path)
            else null
        val light = intent.getBooleanExtra("light", false)
        host.setContent { TabsScreen(scene, picture, light) }
    }
}

@Ui
private fun TabsScreen(scene: String, picture: Bitmap?, light: Boolean) {
    var tab by signal(0)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    LensTheme(dark = !light) {
        Box(
            Modifier.fillMaxSize().drawBehind {
                when {
                    picture != null -> {
                        // Cropped to fill, anchored at the bottom, where the bar is.
                        val scale = maxOf(width / picture.width, height / picture.height)
                        val w = width / scale
                        val h = height / scale
                        val left = (picture.width - w) / 2f
                        canvas.drawBitmap(
                            picture,
                            Rect(
                                left.toInt(),
                                (picture.height - h).toInt(),
                                (left + w).toInt(),
                                picture.height,
                            ),
                            Rect(0, 0, width.toInt(), height.toInt()),
                            paint,
                        )
                    }
                    scene == "white" -> drawRect(0xFFFFFFFF.toInt())
                    scene == "black" -> drawRect(0xFF000000.toInt())
                    else -> {
                        val cell = 8f * density
                        drawRect(0xFFEBEBEB.toInt())
                        for (row in 0..(height / cell).toInt()) for (column in
                            (row % 2)..(width / cell).toInt() step 2) drawRect(
                            0xFF282828.toInt(),
                            column * cell,
                            row * cell,
                            (column + 1) * cell,
                            (row + 1) * cell,
                        )
                    }
                }
            },
            contentAlignment = Alignment.BottomCenter,
        ) {
            var day by signal(0)
            SegmentedControl(
                listOf("Day", "Week", "Month"),
                day,
                onSelect = { day = it },
                Modifier.padding(horizontal = 24.dp).padding(bottom = 160.dp).fillMaxWidth(),
            )
            TabBar(
                listOf(
                    TabItem("Home", Symbols.Rounded.Home),
                    TabItem("Listen", Symbols.Rounded.MusicNote),
                    TabItem("Saved", Symbols.Rounded.Favorite),
                    TabItem("Profile", Symbols.Rounded.Person),
                ),
                tab,
                onSelect = { tab = it },
                action = { Icon(Symbols.Rounded.Search, size = 26.dp) },
            )
        }
    }
}
