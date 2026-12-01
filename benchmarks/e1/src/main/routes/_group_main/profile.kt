package crow.bench.e1.files.profile

import crow.bench.e1.files.Body
import crow.bench.e1.files.LinkText
import crow.bench.e1.files.PageTitle
import crow.bench.e1.routes.Routes
import crow.router.Page
import crow.router.routeConfig
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Link
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

val profileConfig = routeConfig<Routes.Profile> { tab { title = "Profile" } }

@Page
@Ui
fun ProfileScreen() {
    Column(Modifier.padding(24.dp)) {
        Text("Your profile", style = PageTitle)
        Text(
            "Settings covers the tab bar: it's outside the tabs folder.",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Link(Routes.Settings) {
            Text("Open settings", style = LinkText, modifier = Modifier.padding(vertical = 10.dp))
        }
    }
}
