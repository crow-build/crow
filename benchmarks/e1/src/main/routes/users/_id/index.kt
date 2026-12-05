package crow.bench.e1.files.users

import crow.bench.e1.files.Body
import crow.bench.e1.files.LinkText
import crow.bench.e1.files.PageTitle
import crow.bench.e1.UserState
import crow.bench.e1.files.home.UserTab
import crow.bench.e1.routes.Routes
import crow.inject.inject
import crow.router.Page
import crow.router.RouteStack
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

/** Opened from any tab, it stays in that tab (the tab bar stays); deep links may open it. */
val userConfig =
    routeConfig<Routes.Users.Id.Index> {
        stack = RouteStack.ActiveTab
        deepLink = true
    }

/** `/users/{id}?tab=likes`: `id` is the screen's identity, `tab` changes in place. */
@Page
@Ui
fun UserScreen(id: Long, tab: UserTab = UserTab.Posts) {
    val router = router()
    val state = inject<UserState>()
    Column(Modifier.padding(24.dp)) {
        Text("User $id", style = PageTitle)
        Text(
            if (state.following) "Following" else "Follow",
            style = LinkText,
            modifier =
                Modifier.padding(vertical = 10.dp).clickable { state.following = !state.following },
        )
        Text(
            "Showing ${tab.name.lowercase()}",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Text(
            "Show likes",
            style = LinkText,
            modifier =
                Modifier.padding(vertical = 10.dp).clickable {
                    router.updateQuery<Routes.Users.Id.Index> { it.copy(tab = UserTab.Likes) }
                },
        )
        Link(Routes.Users.Id.Posts(id)) {
            Text(
                "All posts by $id",
                style = LinkText,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        }
    }
}
