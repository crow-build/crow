package crow.bench.e1.files

import crow.router.Page
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

/** A catch-all: `/docs/guide/routing` gives `path = [guide, routing]`. */
@Page
@Ui
fun DocsScreen(path: List<String>) {
    Column(Modifier.padding(24.dp)) {
        Text("Docs", style = PageTitle)
        Text(path.joinToString(" › "), style = Body, modifier = Modifier.padding(vertical = 8.dp))
    }
}
