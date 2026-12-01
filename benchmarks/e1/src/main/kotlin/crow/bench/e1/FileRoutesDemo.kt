package crow.bench.e1

import crow.bench.e1.routes.Routes
import crow.router.Router
import crow.router.RouterHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.weight

private val BackLabel =
    TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Medium, color = 0xFF6750A4.toInt())

/**
 * File-based routing (docs/proposal/ROUTING.md): every screen of this demo is a file in
 * `src/main/routes`, and `Routes` and its table are generated from them by the crow.routes Gradle
 * plugin. Tabs keep their own histories, a user page opens in whichever tab is showing, the search
 * screen's query updates in place, and the compose page is a sheet over the tab bar.
 */
@Ui
fun FileRoutesDemo(@Once onBack: () -> Unit) {
    val router = Router(Routes.table)
    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).safeDrawingPadding()) {
        Text(
            "← Demos",
            style = BackLabel,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp).clickable { onBack() },
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            RouterHost(
                router,
                key = "file-routes",
                present = { _, content ->
                    // A sheet: a scrim over the app, the page in a panel at the bottom.
                    Box(
                        Modifier.fillMaxSize().background(0x66000000),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                                .background(0xFFFFFFFF.toInt())
                        ) {
                            content()
                        }
                    }
                },
            )
        }
    }
}
