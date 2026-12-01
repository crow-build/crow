package crow.bench.e1.files

import crow.bench.e1.routes.Routes
import crow.router.Page
import crow.router.Presentation
import crow.router.routeConfig
import crow.router.router
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding

/** A sheet: over the tab bar, the screen below still showing. */
val composeConfig = routeConfig<Routes.Compose> { presentation = Presentation.Sheet }

@Page
@Ui
fun ComposeScreen() {
    val router = router()
    Column(Modifier.padding(24.dp)) {
        Text("New post", style = PageTitle)
        Text(
            "Back, or the button, closes the sheet.",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Text(
            "Discard",
            style = LinkText,
            modifier = Modifier.padding(vertical = 10.dp).clickable { router.dismiss() },
        )
    }
}
