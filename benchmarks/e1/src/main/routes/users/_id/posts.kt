package crow.bench.e1.files.users

import crow.bench.e1.files.Body
import crow.bench.e1.files.PageTitle
import crow.bench.e1.routes.Routes
import crow.router.Page
import crow.router.RouteStack
import crow.router.routeConfig
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

/**
 * Opened cold from a deep link, the user's page goes under it, so back lands somewhere sensible.
 */
val postsConfig =
    routeConfig<Routes.Users.Id.Posts> {
        stack = RouteStack.ActiveTab
        deepLink = true
        parent = { Routes.Users.Id.Index(it.id) }
    }

@Page
@Ui
fun UserPostsScreen(id: Long) {
    Column(Modifier.padding(24.dp)) {
        Text("Posts by $id", style = PageTitle)
        Text("Back goes to the user.", style = Body, modifier = Modifier.padding(vertical = 8.dp))
    }
}
