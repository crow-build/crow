package crow.bench.e1.files.search

import crow.bench.e1.files.Body
import crow.bench.e1.files.LinkText
import crow.bench.e1.files.PageTitle
import crow.bench.e1.routes.Routes
import crow.router.Page
import crow.router.routeConfig
import crow.router.router
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding

val searchConfig = routeConfig<Routes.Search> { tab { title = "Search" } }

enum class Sort {
    Relevant,
    Newest,
}

/**
 * Query params are props: changing them (`updateQuery`) updates this screen in place, with no
 * remount and no push, and the URL follows (`/search?q=crow&sort=newest`).
 */
@Page
@Ui
fun SearchScreen(q: String = "", sort: Sort = Sort.Relevant) {
    val router = router()
    Column(Modifier.padding(24.dp)) {
        Text("Find people", style = PageTitle)
        Text(
            if (q.isEmpty()) "Nothing searched yet"
            else "Results for $q, ${sort.name.lowercase()} first",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Text(
            "Search for crow",
            style = LinkText,
            modifier =
                Modifier.padding(vertical = 10.dp).clickable {
                    router.updateQuery<Routes.Search> { it.copy(q = "crow") }
                },
        )
        Text(
            "Newest first",
            style = LinkText,
            modifier =
                Modifier.padding(vertical = 10.dp).clickable {
                    router.updateQuery<Routes.Search> { it.copy(sort = Sort.Newest) }
                },
        )
        Text(
            "URL: ${router.current?.url}",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}
