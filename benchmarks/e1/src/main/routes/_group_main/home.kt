package crow.bench.e1.files.home

import crow.bench.e1.files.Body
import crow.bench.e1.files.LinkText
import crow.bench.e1.files.PageTitle
import crow.bench.e1.routes.Routes
import crow.router.Page
import crow.router.routeConfig
import crow.router.router
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Link
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding

val homeConfig = routeConfig<Routes.Home> { tab { title = "Home" } }

/** The first tab: typed links to pages in other folders. */
@Page
@Ui
fun HomeScreen() {
    // Read while mounting: click handlers run outside the screen's owner (see `router()`).
    val router = router()
    Column(Modifier.padding(24.dp)) {
        Text("Welcome", style = PageTitle)
        Text(
            "Every screen here is a file in src/main/routes.",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Link(Routes.Users.Id.Index(1)) {
            Text("Ada's profile", style = LinkText, modifier = Modifier.padding(vertical = 10.dp))
        }
        Link(Routes.Users.Id.Index(2, tab = UserTab.Likes)) {
            Text(
                "What Linus liked",
                style = LinkText,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        }
        Link(Routes.Compose) {
            Text("Write a post", style = LinkText, modifier = Modifier.padding(vertical = 10.dp))
        }
        Link(Routes.Docs.Path(listOf("guide", "routing"))) {
            Text(
                "Read the routing guide",
                style = LinkText,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        }
        Text(
            "A broken link",
            style = LinkText,
            modifier = Modifier.padding(vertical = 10.dp).clickable { router.navigate("/nowhere") },
        )
    }
}

/** A user's sections, a query param of the user page. */
enum class UserTab {
    Posts,
    Likes,
}
