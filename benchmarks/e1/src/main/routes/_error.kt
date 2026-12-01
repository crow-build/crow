package crow.bench.e1.files

import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding

/** A page that throws while rendering shows this instead of crashing the app. */
@Ui
fun ErrorScreen(error: Throwable, retry: () -> Unit) {
    Column(Modifier.padding(24.dp)) {
        Text("Something went wrong", style = PageTitle)
        Text(
            error.message ?: error.toString(),
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Text(
            "Try again",
            style = LinkText,
            modifier = Modifier.padding(vertical = 10.dp).clickable { retry() },
        )
    }
}
