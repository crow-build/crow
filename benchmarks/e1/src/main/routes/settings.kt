package crow.bench.e1.files

import crow.router.Page
import crow.runtime.Ui
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.padding

@Page
@Ui
fun SettingsScreen() {
    Column(Modifier.padding(24.dp)) {
        Text("Settings", style = PageTitle)
        Text(
            "A page outside the tabs covers them.",
            style = Body,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}
