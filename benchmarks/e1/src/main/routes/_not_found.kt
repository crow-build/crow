package crow.bench.e1.files

import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

/** URLs no page matches: a link to a page that was removed, a mistyped deep link. */
@Ui
fun NotFound(url: String) {
    Column(Modifier.padding(24.dp)) {
        Text("Not found", style = PageTitle)
        Text("Nothing lives at $url", style = Body, modifier = Modifier.padding(vertical = 8.dp))
    }
}
